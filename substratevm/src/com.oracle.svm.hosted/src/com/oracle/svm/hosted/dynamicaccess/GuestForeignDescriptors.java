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
package com.oracle.svm.hosted.dynamicaccess;

import java.lang.foreign.AddressLayout;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.GroupLayout;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.PaddingLayout;
import java.lang.foreign.SequenceLayout;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaType;

/**
 * Reconstructs immutable foreign function metadata for the builder's ABI lowering. Only layouts and
 * linker options cross this boundary. Libraries, segments and method handles stay in the guest.
 */
public final class GuestForeignDescriptors {
    private GuestForeignDescriptors() {
    }

    /**
     * Create the descriptor of a configured direct upcall in the VM that will bind the target.
     * Descriptors parsed by the builder contain canonical value layouts and their compositions.
     */
    public static JavaConstant asGuestDescriptor(GuestAccess guest, FunctionDescriptor descriptor) {
        if (!guest.isFullyIsolated()) {
            return guest.getSnippetReflection().forObject(descriptor);
        }
        ResolvedJavaType type = guest.lookupType(FunctionDescriptor.class);
        JavaConstant arguments = asGuestLayouts(guest, descriptor.argumentLayouts());
        if (descriptor.returnLayout().isEmpty()) {
            return guest.invokeStatic(guest.lookupMethod(type, "ofVoid", MemoryLayout[].class), arguments);
        }
        return guest.invokeStatic(guest.lookupMethod(type, "of", MemoryLayout.class, MemoryLayout[].class), asGuestLayout(guest, descriptor.returnLayout().get()), arguments);
    }

    private static JavaConstant asGuestLayouts(GuestAccess guest, List<MemoryLayout> layouts) {
        JavaConstant[] elements = layouts.stream().map(layout -> asGuestLayout(guest, layout)).toArray(JavaConstant[]::new);
        return guest.asArrayConstant(guest.lookupType(MemoryLayout.class), elements);
    }

    private static JavaConstant asGuestLayout(GuestAccess guest, MemoryLayout layout) {
        ResolvedJavaType type = guest.lookupType(MemoryLayout.class);
        JavaConstant value = switch (layout) {
            case PaddingLayout padding -> guest.invokeStatic(guest.lookupMethod(type, "paddingLayout", long.class), JavaConstant.forLong(padding.byteSize()));
            case SequenceLayout sequence -> guest.invokeStatic(guest.lookupMethod(type, "sequenceLayout", long.class, MemoryLayout.class), JavaConstant.forLong(sequence.elementCount()),
                            asGuestLayout(guest, sequence.elementLayout()));
            case GroupLayout group -> guest.invokeStatic(guest.lookupMethod(type, group instanceof StructLayout ? "structLayout" : "unionLayout", MemoryLayout[].class),
                            asGuestLayouts(guest, group.memberLayouts()));
            case ValueLayout scalar -> asGuestValueLayout(guest, scalar);
        };
        value = guest.invoke(guest.lookupMethod(type, "withByteAlignment", long.class), value, JavaConstant.forLong(layout.byteAlignment()));
        if (layout.name().isPresent()) {
            value = guest.invoke(guest.lookupMethod(type, "withName", String.class), value, guest.asGuestString(layout.name().get()));
        }
        return value;
    }

    private static JavaConstant asGuestValueLayout(GuestAccess guest, ValueLayout layout) {
        var type = guest.lookupType(ValueLayout.class);
        type.initialize();
        String field = layout instanceof AddressLayout ? "ADDRESS" : "JAVA_" + layout.carrier().getName().toUpperCase(Locale.ROOT);
        JavaConstant value = JVMCIReflectionUtil.readStaticField(type, field);
        if (layout.order() != ByteOrder.nativeOrder()) {
            JavaConstant order = JVMCIReflectionUtil.readStaticField(guest.lookupType(ByteOrder.class), layout.order() == ByteOrder.BIG_ENDIAN ? "BIG_ENDIAN" : "LITTLE_ENDIAN");
            value = guest.invoke(guest.lookupMethod(type, "withOrder", ByteOrder.class), value, order);
        }
        if (layout instanceof AddressLayout address && address.targetLayout().isPresent()) {
            var withTarget = guest.lookupMethod(guest.lookupType(AddressLayout.class), "withTargetLayout", MemoryLayout.class);
            value = guest.invoke(withTarget, value, asGuestLayout(guest, address.targetLayout().get()));
        }
        return value;
    }

    public static FunctionDescriptor descriptor(GuestAccess guest, JavaConstant descriptor) {
        if (!guest.lookupType(FunctionDescriptor.class).isInstance(descriptor)) {
            throw new IllegalArgumentException("Expected a FunctionDescriptor");
        }
        JavaConstant result = optionalValue(guest, read(guest, descriptor, FunctionDescriptor.class, "returnLayout"));
        MemoryLayout[] arguments = layouts(guest, read(guest, descriptor, FunctionDescriptor.class, "argumentLayouts"));
        return result.isNull() ? FunctionDescriptor.ofVoid(arguments) : FunctionDescriptor.of(layout(guest, result), arguments);
    }

    private static JavaConstant read(GuestAccess guest, JavaConstant receiver, Class<?> owner, String name) {
        return guest.invoke(guest.lookupMethod(guest.lookupType(owner), name), receiver);
    }

    private static JavaConstant optionalValue(GuestAccess guest, JavaConstant optional) {
        return guest.invoke(guest.lookupMethod(guest.lookupType(Optional.class), "orElse", Object.class), optional, JavaConstant.NULL_POINTER);
    }

    private static MemoryLayout[] layouts(GuestAccess guest, JavaConstant list) {
        JavaConstant array = read(guest, list, List.class, "toArray");
        return guest.asGuestArrayElements(array, guest.lookupType(Object.class)).map(element -> layout(guest, element)).toArray(MemoryLayout[]::new);
    }

    private static MemoryLayout layout(GuestAccess guest, JavaConstant value) {
        MemoryLayout result;
        if (guest.lookupType(ValueLayout.class).isInstance(value)) {
            result = valueLayout(guest, value);
        } else if (guest.lookupType(PaddingLayout.class).isInstance(value)) {
            result = MemoryLayout.paddingLayout(read(guest, value, MemoryLayout.class, "byteSize").asLong());
        } else if (guest.lookupType(SequenceLayout.class).isInstance(value)) {
            long count = read(guest, value, SequenceLayout.class, "elementCount").asLong();
            result = MemoryLayout.sequenceLayout(count, layout(guest, read(guest, value, SequenceLayout.class, "elementLayout")));
        } else {
            MemoryLayout[] members = layouts(guest, read(guest, value, GroupLayout.class, "memberLayouts"));
            result = guest.lookupType(StructLayout.class).isInstance(value) ? MemoryLayout.structLayout(members) : MemoryLayout.unionLayout(members);
        }
        long alignment = read(guest, value, MemoryLayout.class, "byteAlignment").asLong();
        result = result.withByteAlignment(alignment);
        JavaConstant name = optionalValue(guest, read(guest, value, MemoryLayout.class, "name"));
        return name.isNull() ? result : result.withName(guest.asHostString(name));
    }

    @SuppressWarnings("restricted")
    private static ValueLayout valueLayout(GuestAccess guest, JavaConstant value) {
        JavaConstant carrier = read(guest, value, ValueLayout.class, "carrier");
        ResolvedJavaType type = guest.getProviders().getConstantReflection().asJavaType(carrier);
        ValueLayout result = switch (type.getJavaKind()) {
            case Boolean -> ValueLayout.JAVA_BOOLEAN;
            case Byte -> ValueLayout.JAVA_BYTE;
            case Short -> ValueLayout.JAVA_SHORT;
            case Char -> ValueLayout.JAVA_CHAR;
            case Int -> ValueLayout.JAVA_INT;
            case Long -> ValueLayout.JAVA_LONG;
            case Float -> ValueLayout.JAVA_FLOAT;
            case Double -> ValueLayout.JAVA_DOUBLE;
            case Object -> {
                JavaConstant target = optionalValue(guest, read(guest, value, AddressLayout.class, "targetLayout"));
                yield target.isNull() ? ValueLayout.ADDRESS : ValueLayout.ADDRESS.withTargetLayout(layout(guest, target));
            }
            default -> throw new IllegalArgumentException("Unsupported value layout carrier: " + type);
        };
        JavaConstant order = read(guest, value, ValueLayout.class, "order");
        JavaConstant bigEndian = JVMCIReflectionUtil.readStaticField(guest.lookupType(ByteOrder.class), "BIG_ENDIAN");
        return result.withOrder(order.equals(bigEndian) ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
    }

    public static Linker.Option option(GuestAccess guest, JavaConstant value) {
        ResolvedJavaType type = guest.getProviders().getMetaAccess().lookupJavaType(value);
        if (!guest.lookupType(Linker.Option.class).isInstance(value)) {
            throw new IllegalArgumentException("Expected a Linker.Option");
        }
        // Linker.Option is sealed. Its public API has factories, but no accessors for the arguments.
        return switch (type.toClassName()) {
            case "jdk.internal.foreign.abi.LinkerOptions$FirstVariadicArg" -> Linker.Option.firstVariadicArg(guest.invoke(guest.lookupMethod(type, "index"), value).asInt());
            case "jdk.internal.foreign.abi.LinkerOptions$Critical" -> Linker.Option.critical(guest.invoke(guest.lookupMethod(type, "allowHeapAccess"), value).asBoolean());
            case "jdk.internal.foreign.abi.LinkerOptions$CaptureCallState" -> captureState(guest, guest.invoke(guest.lookupMethod(type, "mask"), value).asInt());
            default -> throw new IllegalArgumentException("Unsupported linker option: " + type);
        };
    }

    private static Linker.Option captureState(GuestAccess guest, int mask) {
        var states = guest.lookupBootClassLoaderType("jdk.internal.foreign.abi.CapturableState");
        var maskFromName = guest.lookupMethod(states, "maskFromName", String.class);
        List<String> names = new ArrayList<>();
        int remaining = mask;
        for (MemoryLayout member : Linker.Option.captureStateLayout().memberLayouts()) {
            if (member.name().isPresent()) {
                String name = member.name().get();
                int bit = guest.invokeStatic(maskFromName, guest.asGuestString(name)).asInt();
                if ((remaining & bit) != 0) {
                    names.add(name);
                    remaining &= ~bit;
                }
            }
        }
        if (remaining != 0) {
            throw new IllegalArgumentException("Unrecognized call state mask: " + mask);
        }
        return Linker.Option.captureCallState(names.toArray(String[]::new));
    }
}
