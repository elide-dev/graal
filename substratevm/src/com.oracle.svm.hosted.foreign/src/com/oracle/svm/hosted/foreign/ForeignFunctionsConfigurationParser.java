/*
 * Copyright (c) 2023, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.foreign;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.Linker.Option;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodType;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.graalvm.collections.EconomicMap;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;

import com.oracle.svm.configure.ConfigurationParserOption;
import com.oracle.svm.configure.ForeignConfigurationParser;
import com.oracle.svm.configure.UnresolvedAccessCondition;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.classinitialization.ClassInitializationSupport;
import com.oracle.svm.hosted.foreign.MemoryLayoutParser.MemoryLayoutParserException;
import com.oracle.svm.hosted.reflect.NativeImageConditionResolver;
import com.oracle.svm.shared.util.BasedOnJDKFile;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.TypeResult;

import jdk.graal.compiler.util.json.JsonFormatter;
import jdk.graal.compiler.util.json.JsonParserException;
import jdk.internal.foreign.layout.ValueLayouts;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;

@BasedOnJDKFile("https://github.com/graalvm/labs-openjdk/blob/jdk-25+22/src/java.base/share/classes/jdk/internal/foreign/abi/LinkerOptions.java")
@Platforms(Platform.HOSTED_ONLY.class)
public class ForeignFunctionsConfigurationParser extends ForeignConfigurationParser<FunctionDescriptor, Linker.Option[]> {
    private static final String DOWNCALL_OPTION_CAPTURE_CALL_STATE = "captureCallState";
    private static final String DOWNCALL_OPTION_FIRST_VARIADIC_ARG = "firstVariadicArg";
    private static final String DOWNCALL_OPTION_CRITICAL = "critical";
    private static final String DOWNCALL_OPTION_ALLOW_HEAP_ACCESS = "allowHeapAccess";

    private static final Linker.Option[] EMPTY_OPTIONS = new Linker.Option[0];

    /** Configuration identifies a callback by method. Its handle is created in the owning VM. */
    interface RegistrationSupport extends StronglyTypedRuntimeForeignAccessSupport {
        void registerConfiguredDirectUpcall(AccessCondition condition, ResolvedJavaMethod target, FunctionDescriptor descriptor, Option[] options);
    }

    private final ImageClassLoader imageClassLoader;
    private final NativeImageConditionResolver conditionResolver;
    private final RegistrationSupport accessSupport;
    private final Map<String, MemoryLayout> canonicalLayouts;

    ForeignFunctionsConfigurationParser(ImageClassLoader imageClassLoader, RegistrationSupport access, Map<String, MemoryLayout> canonicalLayouts) {
        super(EnumSet.of(ConfigurationParserOption.STRICT_CONFIGURATION));
        this.imageClassLoader = imageClassLoader;
        this.conditionResolver = new NativeImageConditionResolver(imageClassLoader, ClassInitializationSupport.singleton());
        this.accessSupport = access;
        this.canonicalLayouts = canonicalLayouts;
    }

    @Override
    protected EnumSet<ConfigurationParserOption> supportedOptions() {
        EnumSet<ConfigurationParserOption> base = super.supportedOptions();
        base.add(ConfigurationParserOption.PRINT_MISSING_ELEMENTS);
        return base;
    }

    @Override
    protected void registerDowncall(UnresolvedAccessCondition condition, FunctionDescriptor descriptor, Option[] options) {
        TypeResult<AccessCondition> typeResult = conditionResolver.resolveCondition(condition);
        if (!typeResult.isPresent()) {
            return;
        }
        accessSupport.registerForDowncall(typeResult.get(), descriptor, options);
    }

    @Override
    protected void registerUpcall(UnresolvedAccessCondition condition, FunctionDescriptor descriptor, Option[] options) {
        TypeResult<AccessCondition> typeResult = conditionResolver.resolveCondition(condition);
        if (!typeResult.isPresent()) {
            return;
        }
        accessSupport.registerForUpcall(typeResult.get(), descriptor, options);
    }

    private ResolvedJavaType resolveOwner(String className, String methodName) {
        var owner = imageClassLoader.guestTypes.findType(className, false);
        if (!owner.isPresent()) {
            handleMissingElement(owner.getException(), "Cannot find class '%s' used to register method '%s' for a direct upcall.", className, methodName);
            return null;
        }
        return owner.get();
    }

    @Override
    protected void registerDirectUpcallWithDescriptor(UnresolvedAccessCondition condition, String className, String methodName, FunctionDescriptor descriptor, Option[] options) {
        TypeResult<AccessCondition> typeResult = conditionResolver.resolveCondition(condition);
        if (!typeResult.isPresent()) {
            return;
        }

        ResolvedJavaType owner = resolveOwner(className, methodName);
        if (owner == null) {
            return;
        }
        MethodType methodType = descriptor.toMethodType();
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType[] parameters = methodType.parameterList().stream().map(guest::lookupType).toArray(ResolvedJavaType[]::new);
        ResolvedJavaMethod target = JVMCIReflectionUtil.getDeclaredMethod(true, owner, methodName, guest.lookupType(methodType.returnType()), parameters);
        if (target == null) {
            handleMissingElement(new NoSuchMethodException(methodName), "Method '%s.%s(%s)' could not be registered as an upcall target method. " +
                            "Please verify that the method is present and that the parameter types match.",
                            className, methodName, methodType);
            return;
        }
        accessSupport.registerConfiguredDirectUpcall(typeResult.get(), target, descriptor, options);
    }

    @Override
    protected void registerDirectUpcallWithoutDescriptor(UnresolvedAccessCondition condition, String className, String methodName, EconomicMap<String, Object> optionsMap) {
        TypeResult<AccessCondition> typeResult = conditionResolver.resolveCondition(condition);
        if (!typeResult.isPresent()) {
            return;
        }

        ResolvedJavaType owner = resolveOwner(className, methodName);
        if (owner == null) {
            return;
        }
        boolean found = false;
        for (ResolvedJavaMethod method : owner.getDeclaredMethods(false)) {
            if (!methodName.equals(method.getName())) {
                continue;
            }
            found = true;
            FunctionDescriptor descriptor;
            try {
                descriptor = deriveFunctionDescriptor(method);
            } catch (AmbiguousParameterType | InvalidCarrierType e) {
                handleMissingElement(e);
                continue;
            }
            Option[] options = createUpcallOptions(optionsMap, descriptor);
            try {
                accessSupport.registerConfiguredDirectUpcall(typeResult.get(), method, descriptor, options);
            } catch (IllegalArgumentException e) {
                handleMissingElement(e, "Could not register direct upcall stub '%s.%s%s'", className, methodName, descriptor.toMethodType());
            }
        }
        if (!found) {
            handleMissingElement(new NoSuchMethodException(methodName), "Cannot find method '%s.%s' for a direct upcall.", className, methodName);
        }
    }

    private static FunctionDescriptor deriveFunctionDescriptor(ResolvedJavaMethod method) {
        MemoryLayout result = deriveMemoryLayout(method, null, method.getSignature().getReturnType(method.getDeclaringClass()));
        MemoryLayout[] arguments = Arrays.stream(method.getParameters()).map(p -> deriveMemoryLayout(method, p.getName(), p.getType())).toArray(MemoryLayout[]::new);
        return result != null ? FunctionDescriptor.of(result, arguments) : FunctionDescriptor.ofVoid(arguments);
    }

    private static MemoryLayout deriveMemoryLayout(ResolvedJavaMethod method, String parameterName, JavaType type) {
        JavaKind kind = type.getJavaKind();
        if (parameterName == null && kind == JavaKind.Void) {
            return null;
        }
        if (kind.isPrimitive()) {
            return ValueLayouts.valueLayout(kind.toJavaClass(), ByteOrder.nativeOrder());
        }
        if (type.resolve(method.getDeclaringClass()).equals(GuestAccess.get().lookupType(MemorySegment.class))) {
            throw new AmbiguousParameterType(String.format("%s type \"%s\" of method \"%s\" requires additional information. " +
                            "Please specify the layout (such as 'struct', or void* for a pointer) for the parameter and return types.",
                            describe(parameterName), type.toJavaName(), method.format("%H.%n")));
        }
        throw new InvalidCarrierType(String.format("%s type \"%s\" of method \"%s\" cannot be mapped to a ValueLayout. " +
                        "This method cannot be used for a direct upcall. " +
                        "To select another overload, specify the parameter and return types.",
                        describe(parameterName), type.toJavaName(), method.format("%H.%n")));
    }

    private static String describe(String parameterName) {
        return parameterName != null ? "Parameter \"" + parameterName + "\" with" : "Return";
    }

    @Override
    protected FunctionDescriptor createFunctionDescriptor(String returnType, List<String> parameterTypes) {
        try {
            Optional<MemoryLayout> returnLayout = MemoryLayoutParser.parseAllowVoid(returnType, canonicalLayouts);
            MemoryLayout[] parameterLayouts = parseParameterTypes(parameterTypes);
            return returnLayout.map(memoryLayout -> FunctionDescriptor.of(memoryLayout, parameterLayouts)).orElseGet(() -> FunctionDescriptor.ofVoid(parameterLayouts));
        } catch (MemoryLayoutParserException e) {
            throw new JsonParserException(e.getMessage());
        }
    }

    private MemoryLayout[] parseParameterTypes(List<String> parameterTypes) throws MemoryLayoutParserException {
        MemoryLayout[] parameterLayouts = new MemoryLayout[parameterTypes.size()];
        for (int i = 0; i < parameterLayouts.length; i++) {
            parameterLayouts[i] = MemoryLayoutParser.parse(parameterTypes.get(i), canonicalLayouts);
        }
        return parameterLayouts;
    }

    /**
     * Parses the options allowed for downcalls. This needs to be consistent with
     * {@link jdk.internal.foreign.abi.LinkerOptions#forDowncall}.
     */
    @Override
    protected Option[] createDowncallOptions(EconomicMap<String, Object> map, FunctionDescriptor desc) {
        checkAttributes(map, "options", List.of(), List.of(DOWNCALL_OPTION_FIRST_VARIADIC_ARG, DOWNCALL_OPTION_CAPTURE_CALL_STATE, DOWNCALL_OPTION_CRITICAL));

        ArrayList<Option> res = new ArrayList<>();
        if (map.containsKey(DOWNCALL_OPTION_FIRST_VARIADIC_ARG)) {
            int firstVariadic = (int) asLong(map.get(DOWNCALL_OPTION_FIRST_VARIADIC_ARG), "");
            if (firstVariadic < 0 || firstVariadic > desc.argumentLayouts().size()) {
                throw new JsonParserException(DOWNCALL_OPTION_FIRST_VARIADIC_ARG + ": Index '" + firstVariadic + "' not in bounds for desc: " + desc);
            }
            res.add(Linker.Option.firstVariadicArg(firstVariadic));
        }
        if (map.containsKey(DOWNCALL_OPTION_CAPTURE_CALL_STATE)) {
            if (asBoolean(map.get(DOWNCALL_OPTION_CAPTURE_CALL_STATE, ""), DOWNCALL_OPTION_CAPTURE_CALL_STATE)) {
                /*
                 * We just need to know if a call state will be captured. For creating the stub, it
                 * doesn't matter which state exactly is captured because the stub will get this
                 * information from the run-time NativeEntryPoint object. So, we always use
                 * 'Linker.Option.captureCallState("errno")' here.
                 */
                res.add(Linker.Option.captureCallState("errno"));
            }
        }
        if (map.containsKey(DOWNCALL_OPTION_CRITICAL)) {
            var criticalOpt = map.get(DOWNCALL_OPTION_CRITICAL, "");
            if (criticalOpt instanceof EconomicMap<?, ?>) {
                @SuppressWarnings("unchecked")
                var criticalMap = (EconomicMap<String, Object>) criticalOpt;
                checkAttributes(criticalMap, DOWNCALL_OPTION_CRITICAL, List.of(), List.of(DOWNCALL_OPTION_ALLOW_HEAP_ACCESS));
                var allowHeapAccess = false;
                if (criticalMap.containsKey(DOWNCALL_OPTION_ALLOW_HEAP_ACCESS)) {
                    allowHeapAccess = asBoolean(criticalMap.get(DOWNCALL_OPTION_ALLOW_HEAP_ACCESS), DOWNCALL_OPTION_ALLOW_HEAP_ACCESS);
                }
                res.add(Linker.Option.critical(allowHeapAccess));
            } else {
                throw new JsonParserException(DOWNCALL_OPTION_ALLOW_HEAP_ACCESS + " should be a boolean or a map");
            }
        }

        return res.toArray(Linker.Option[]::new);
    }

    /**
     * Parses the options allowed for upcalls (currently, no options are allowed). This needs to be
     * consistent with {@link jdk.internal.foreign.abi.LinkerOptions#forUpcall}.
     */
    @Override
    protected Option[] createUpcallOptions(EconomicMap<String, Object> map, FunctionDescriptor desc) {
        checkAttributes(map, "options", List.of(), List.of());
        return EMPTY_OPTIONS;
    }

    @Override
    protected void handleRegistrationError(Exception cause, EconomicMap<String, Object> map) {
        handleMissingElement(cause, "Could not register foreign stub '%s'", JsonFormatter.formatJson(map));
    }

    protected void handleMissingElement(Throwable cause, String format, Object... args) {
        if (checkOption(ConfigurationParserOption.PRINT_MISSING_ELEMENTS)) {
            String message = format.formatted(args);
            if (cause != null) {
                message += " Reason: " + cause + '.';
            }
            LogUtils.warning(message);
        }
    }

    protected void handleMissingElement(Throwable reason) {
        if (checkOption(ConfigurationParserOption.PRINT_MISSING_ELEMENTS)) {
            LogUtils.warning(reason.toString());
        }
    }

    @SuppressWarnings("serial")
    private static final class AmbiguousParameterType extends RuntimeException {

        AmbiguousParameterType(String message) {
            super(message);
        }
    }

    @SuppressWarnings("serial")
    private static final class InvalidCarrierType extends RuntimeException {

        InvalidCarrierType(String message) {
            super(message);
        }
    }
}
