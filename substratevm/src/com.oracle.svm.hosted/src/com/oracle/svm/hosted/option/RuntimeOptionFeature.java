/*
 * Copyright (c) 2014, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.option;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.graalvm.collections.EconomicSet;
import org.graalvm.collections.UnmodifiableEconomicMap;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CLongPointer;
import org.graalvm.nativeimage.hosted.Feature;

import com.oracle.graal.pointsto.ObjectScanner;
import com.oracle.graal.pointsto.heap.ImageHeapConstant;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.IsolateArgumentParser;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.graal.RuntimeCompilation;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.guest.staging.SubstrateGuestOptions;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey;
import com.oracle.svm.guest.staging.option.RuntimeOptionKey.RuntimeOptionKeyFlag;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.option.RuntimeOptionSetup;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues.Origin;
import com.oracle.svm.hosted.NativeImageGenerator;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.c.AppLayerCGlobalTracking;
import com.oracle.svm.hosted.c.CGlobalDataFeature;
import com.oracle.svm.hosted.heap.ImageHeapObjectAdder;
import com.oracle.svm.hosted.image.ImageHeapReasonSupport;
import com.oracle.svm.hosted.image.NativeImageHeap;
import com.oracle.svm.hosted.imagelayer.LayeredImageUtils;
import com.oracle.svm.hosted.meta.HostedUniverse;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.MultiOptionValue;
import com.oracle.svm.shared.option.ReplacingLocatableMultiOptionValue;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;

import jdk.graal.compiler.options.OptionDescriptor;
import jdk.graal.compiler.options.OptionKey;
import jdk.graal.compiler.options.OptionsParser;
import jdk.graal.compiler.vmaccess.InvocationException;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;

@AutomaticallyRegisteredFeature
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = NoLayeredCallbacks.class)
public class RuntimeOptionFeature implements InternalFeature, IsolateArgumentParser.DefaultValuesProvider {

    private static final String LAYERED_DEFAULT_VALUES_NAME = "__svm_layer_default_isolate_option_values";
    private static final String LAYERED_DEFAULT_STRINGS_NAME = "__svm_layer_default_isolate_option_strings";

    /* Default values arrays used by {@link IsolateArgumentParser}. */
    private CGlobalData<CLongPointer> defaultValues;
    private CGlobalData<CCharPointer> defaultStrings;

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return ImageLayerBuildingSupport.buildingImageLayer() ? List.of(CGlobalDataFeature.class) : List.of();
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            GuestAccess guest = GuestAccess.get();
            guest.invokeStatic(guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "installParser"));
        }

        if (ImageLayerBuildingSupport.buildingSharedLayer()) {
            // Every shared layer references the payload installed by the final application.
            defaultValues = CGlobalDataFactory.forApplicationLayerSymbol(LAYERED_DEFAULT_VALUES_NAME);
            defaultStrings = CGlobalDataFactory.forApplicationLayerSymbol(LAYERED_DEFAULT_STRINGS_NAME);
        } else if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
            HostedOptionParser optionParser = ((FeatureImpl.AfterRegistrationAccessImpl) access).getImageClassLoader().classLoaderSupport.getHostedOptionParser();
            defaultValues = CGlobalDataFactory.createBytes(() -> layeredCreateDefaultValues(optionParser), LAYERED_DEFAULT_VALUES_NAME);
            defaultStrings = CGlobalDataFactory.createBytes(() -> layeredCreateDefaultStrings(optionParser), LAYERED_DEFAULT_STRINGS_NAME);
            AppLayerCGlobalTracking appLayerTracking = CGlobalDataFeature.singleton().getAppLayerCGlobalTracking();
            appLayerTracking.registerCGlobalWithPriorLayerReference(defaultValues);
            appLayerTracking.registerCGlobalWithPriorLayerReference(defaultStrings);
        } else {
            defaultValues = CGlobalDataFactory.createBytes(IsolateArgumentParser::createDefaultValues);
            defaultStrings = CGlobalDataFactory.createBytes(IsolateArgumentParser::createDefaultStrings);
        }
        if (ImageLayerBuildingSupport.buildingImageLayer()) {
            ImageSingletons.add(IsolateArgumentParser.DefaultValuesProvider.class, this);
        }
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        FeatureImpl.DuringSetupAccessImpl access = (FeatureImpl.DuringSetupAccessImpl) a;
        GuestAccess guest = GuestAccess.get();
        if (ImageLayerBuildingSupport.firstImageBuild()) {
            var collect = guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "collectOptionKey", OptionKey.class);
            // The builder also carries compiler keys without runtime argument descriptors.
            var keyType = NativeImageGenerator.BuilderFeature.enabled() ? guest.lookupType(RuntimeOptionKey.class) : guest.elements.jdk_graal_compiler_options_OptionKey;
            access.registerObjectReachableCallback((_, key, reason) -> {
                try {
                    guest.invokeStatic(collect, key);
                } catch (InvocationException failure) {
                    StringBuilder trace = new StringBuilder("Failed to collect a runtime option in the application VM.");
                    ObjectScanner.buildObjectBacktrace(access.getBigBang(), reason, trace);
                    throw VMError.shouldNotReachHere(trace.toString(), failure);
                }
            }, keyType);
        } else {
            var shared = guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "requiresSharedKey", OptionKey.class);
            access.registerObjectReachableCallback((analysisAccess, key, reason) -> {
                if (guest.invokeStatic(shared, key).asBoolean()) {
                    var constant = (ImageHeapConstant) access.getUniverse().lookup(key);
                    VMError.guarantee(constant.isInSharedLayer(), "Newly seen key outside of base layer %s", key);
                }
            }, guest.elements.jdk_graal_compiler_options_OptionKey);
            if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
                ImageHeapObjectAdder.singleton().registerObjectAdder(this::addDefaultValuesObject);
            }
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        FeatureImpl.BeforeAnalysisAccessImpl accessImpl = (FeatureImpl.BeforeAnalysisAccessImpl) access;
        HostedOptionParser optionParser = accessImpl.getImageClassLoader().classLoaderSupport.getHostedOptionParser();
        boolean firstImage = ImageLayerBuildingSupport.firstImageBuild();
        // The runtime singleton accessor is folded when the builder itself is compiled.
        var parser = firstImage ? ImageSingletons.lookup(IsolateArgumentParser.class) : null;
        if (firstImage) {
            GuestAccess guest = GuestAccess.get();
            guest.invokeStatic(guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "registerRequiredOptions"));
            if (ImageLayerBuildingSupport.buildingInitialLayer() && RuntimeCompilation.isEnabled()) {
                var collect = guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "collectOptionKey", OptionKey.class);
                // The application compiler will use Graal options after the base parser is sealed.
                for (var descriptor : optionParser.getAllRuntimeOptions().getValues()) {
                    String owner = descriptor.getDeclaringClass().getName();
                    if (owner.startsWith("jdk.graal.compiler.") || owner.startsWith("com.oracle.svm.graal.") ||
                                    owner.startsWith("com.oracle.graal.compiler.") || owner.startsWith("com.oracle.graal.phases.") ||
                                    (descriptor.getOptionKey() instanceof RuntimeOptionKey<?> key && key.shouldCopyToCompilationIsolate())) {
                        var field = registerOptionAsRead(accessImpl, descriptor.getDeclaringClass(), descriptor.getFieldName());
                        guest.invokeStatic(collect, guestOptionKey(field, descriptor.getOptionKey()));
                    }
                }
            }
        }
        for (var descriptor : optionParser.getAllRuntimeOptions().getValues()) {
            if (descriptor.getOptionKey() instanceof RuntimeOptionKey<?> runtimeOptionKey && runtimeOptionKey.shouldRegisterForIsolateArgumentParser()) {
                if (firstImage) {
                    /*
                     * The list of options IsolateArgumentParser has to parse, is built dynamically,
                     * to include only options of the current configuration. Here, all options that
                     * should get parsed by the IsolateArgumentParser are added to this list.
                     */
                    parser.register(runtimeOptionKey);
                    var field = registerOptionAsRead(accessImpl, descriptor.getDeclaringClass(), descriptor.getFieldName());
                    if (GuestAccess.get().isFullyIsolated()) {
                        registerGuestIsolateOption(field, runtimeOptionKey);
                    }
                } else {
                    /*
                     * All runtime options must have already been installed within the base layer.
                     * Within the extension layer we only confirm they are present.
                     */
                    assert IsolateArgumentParser.getHostedOptionIndex(runtimeOptionKey) >= 0;
                }
            }
        }

        if (firstImage) {
            parser.sealOptions();
            GuestAccess guest = GuestAccess.get();
            if (guest.isFullyIsolated()) {
                var parserType = guest.lookupType(IsolateArgumentParser.class);
                guest.invoke(guest.lookupMethod(parserType, "sealOptions"), GuestImageSingletonSupport.lookup(parserType));
            }
        } else if (ImageLayerBuildingSupport.buildingApplicationLayer()) {
            /* Ensure that the default values are registered and seen by the analysis. */
            CGlobalDataFeature.singleton().registerWithGlobalSymbol(defaultValues);
            CGlobalDataFeature.singleton().registerWithGlobalSymbol(defaultStrings);
            var universe = ((FeatureImpl.BeforeAnalysisAccessImpl) access).getUniverse();
            LayeredImageUtils.registerObjectAsEmbeddedRoot(universe, defaultValues);
            LayeredImageUtils.registerObjectAsEmbeddedRoot(universe, defaultStrings);
        }
    }

    /**
     * Only the options declared by the guest are used by its hosted code. Keys are compared by
     * identity, so translate explicit overrides through the declaring fields in the guest VM.
     * Keeping defaults out of the map preserves HostedOptionKey.hasBeenSet().
     */
    public static void installGuestHostedValues(UnmodifiableEconomicMap<OptionKey<?>, Object> options, ImageClassLoader loader) {
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            return;
        }
        /*
         * The private runtime archive does not publish service providers. Let the generated
         * descriptors attach to their guest option keys before any fold reads their values.
         * Substitution predicates also need hosted descriptors to format command-line options.
         */
        for (var descriptors : OptionsParser.getOptionsLoader()) {
            if (loader.hasGuestRuntimeBytecodes(descriptors.getClass())) {
                var type = guest.lookupType(descriptors.getClass());
                JavaConstant provider = JVMCIReflectionUtil.newInstance(type);
                var get = guest.lookupMethod(type, "get", String.class);
                for (OptionDescriptor descriptor : descriptors) {
                    JavaConstant result = guest.invoke(get, provider, guest.asGuestString(descriptor.getName()));
                    VMError.guarantee(!result.isNull(), "Missing guest option descriptor %s", descriptor.getName());
                }
            }
        }
        List<JavaConstant> keys = new ArrayList<>();
        List<JavaConstant> values = new ArrayList<>();
        var stagingModule = guest.getModule(guest.lookupType(SubstrateGuestOptions.class));
        for (OptionDescriptor descriptor : loader.classLoaderSupport.getHostedOptionParser().getAllHostedOptions().getValues()) {
            OptionKey<?> key = descriptor.getOptionKey();
            Class<?> holder = descriptor.getDeclaringClass();
            // Leave lists of build inputs (search paths, metadata resources, etc.) in the
            // builder. Guest C directives also need the selected garbage collectors.
            if (options.containsKey(key) && (key == SubstrateOptions.SupportedGCs || !(options.get(key) instanceof MultiOptionValue<?>))) {
                boolean packaged = loader.hasGuestRuntimeBytecodes(holder);
                var guestHolder = packaged ? guest.lookupType(holder) : guest.optionalLookupType(holder);
                if (!packaged && (guestHolder == null || !stagingModule.equals(guest.getModule(guestHolder)))) {
                    continue;
                }
                guestHolder.initialize();
                keys.add(JVMCIReflectionUtil.readStaticField(guestHolder, descriptor.getFieldName()));
                if (key == SubstrateOptions.SupportedGCs) {
                    var collectors = (ReplacingLocatableMultiOptionValue.DelimitedString) options.get(key);
                    var factory = guest.lookupMethod(guest.lookupType(ReplacingLocatableMultiOptionValue.DelimitedString.class), "buildWithCommaDelimiter", String[].class);
                    values.add(guest.invokeStatic(factory, guest.asGuestStringArray(collectors.values().toArray(String[]::new))));
                } else {
                    values.add(asGuestValue(guest, options.get(key)));
                }
            }
        }
        var install = guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "installHostedValues", OptionKey[].class, Object[].class);
        guest.invokeStatic(install, guest.asArrayConstant(guest.elements.jdk_graal_compiler_options_OptionKey, keys.toArray(JavaConstant[]::new)),
                        guest.asArrayConstant(guest.elements.java_lang_Object, values.toArray(JavaConstant[]::new)));
    }

    /**
     * The builder keeps its own values for compilation. Copy the explicit defaults to the
     * isolated VM using the corresponding guest option fields, so that updates to the option
     * cache affect the same keys that the runtime parser will see.
     */
    public static void installGuestValues(UnmodifiableEconomicMap<OptionKey<?>, Object> options, EconomicSet<String> names) {
        GuestAccess guest = GuestAccess.get();
        if (!guest.isFullyIsolated()) {
            return;
        }
        JavaConstant[] keys = new JavaConstant[options.size()];
        JavaConstant[] values = new JavaConstant[options.size()];
        int index = 0;
        var cursor = options.getEntries();
        while (cursor.advance()) {
            keys[index] = guestOptionKey(cursor.getKey());
            values[index++] = asGuestValue(guest, cursor.getValue());
        }
        var install = guest.lookupMethod(guest.lookupType(RuntimeOptionSetup.class), "installValues", String[].class, OptionKey[].class, Object[].class);
        guest.invokeStatic(install, guest.asGuestStringArray(names.toArray(new String[names.size()])),
                        guest.asArrayConstant(guest.elements.jdk_graal_compiler_options_OptionKey, keys), guest.asArrayConstant(guest.lookupType(Object.class), values));
    }

    /**
     * A platform feature can supply a default after the initial options have been copied. Update
     * both option stores so the guest's isolate argument parser emits the same native default.
     */
    public static <T> void setRuntimeDefault(RuntimeOptionKey<T> key, T value) {
        if (key.hasBeenSet()) {
            return;
        }
        key.update(value, Origin.BuildTime);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var update = guest.lookupMethod(guest.lookupType(RuntimeOptionKey.class), "update", Object.class, Origin.class);
            guest.invoke(update, guestOptionKey(key), asGuestValue(guest, value), asGuestValue(guest, Origin.BuildTime));
        }
    }

    private static JavaConstant asGuestValue(GuestAccess guest, Object value) {
        if (value == null) {
            return JavaConstant.NULL_POINTER;
        }
        if (value instanceof String string) {
            return guest.asGuestString(string);
        }
        if (value instanceof Enum<?> constant) {
            return JVMCIReflectionUtil.readStaticField(guest.lookupType(constant.getDeclaringClass()), constant.name());
        }
        JavaConstant primitive = JavaConstant.forBoxedPrimitive(value);
        VMError.guarantee(primitive != null, "Unsupported guest option value of type %s", value.getClass());
        return guest.boxPrimitive(primitive);
    }

    @Override
    public CGlobalData<CLongPointer> getDefaultValues() {
        return Objects.requireNonNull(defaultValues);
    }

    @Override
    public CGlobalData<CCharPointer> getDefaultStrings() {
        return Objects.requireNonNull(defaultStrings);
    }

    /**
     * Creates a list of the {@link RuntimeOptionKeyFlag#RegisterForIsolateArgumentParser} option
     * key values. The order of this list must be the same as seen in the initial layer.
     */
    private static byte[] layeredCreateDefaultValues(HostedOptionParser optionParser) {
        List<RuntimeOptionKey<?>> options = layeredIsolateArgumentOptions(optionParser);
        return IsolateArgumentParser.createDefaultValuesArray(options);
    }

    private static byte[] layeredCreateDefaultStrings(HostedOptionParser optionParser) {
        List<RuntimeOptionKey<?>> options = layeredIsolateArgumentOptions(optionParser);
        return IsolateArgumentParser.createDefaultStringsArray(options);
    }

    private static ArrayList<RuntimeOptionKey<?>> layeredIsolateArgumentOptions(HostedOptionParser optionParser) {
        ArrayList<RuntimeOptionKey<?>> runtimeKeys = new ArrayList<>();
        for (var descriptor : optionParser.getAllRuntimeOptions().getValues()) {
            if (descriptor.getOptionKey() instanceof RuntimeOptionKey<?> runtimeOptionKey && runtimeOptionKey.shouldRegisterForIsolateArgumentParser()) {
                runtimeKeys.add(runtimeOptionKey);
            }
        }
        runtimeKeys.sort(Comparator.comparingInt(IsolateArgumentParser::getHostedOptionIndex));
        return runtimeKeys;
    }

    private void addDefaultValuesObject(NativeImageHeap heap, @SuppressWarnings("unused") HostedUniverse hUniverse) {
        Object addReason = ImageHeapReasonSupport.singleton().description("Registered as a required heap constant within RuntimeOptionFeature");

        heap.addObject(defaultValues, false, addReason);
        heap.addObject(defaultStrings, false, addReason);
    }

    public static ResolvedJavaField registerOptionAsRead(FeatureImpl.BeforeAnalysisAccessImpl access, Class<?> clazz, String fieldName) {
        var field = JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.get().lookupType(clazz), fieldName);
        access.registerAsRead(access.getUniverse().lookup(field), "it is a runtime option field");
        return field;
    }

    /**
     * The builder selects the active isolate options and emits their native defaults. The guest
     * parser must use the same indices but its own static keys, since lookup compares by identity.
     */
    private static void registerGuestIsolateOption(ResolvedJavaField field, RuntimeOptionKey<?> option) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant key = guestOptionKey(field, option);
        var type = guest.lookupType(IsolateArgumentParser.class);
        guest.invoke(guest.lookupMethod(type, "register", RuntimeOptionKey.class), GuestImageSingletonSupport.lookup(type), key);
        int index = guest.invokeStatic(guest.lookupMethod(type, "getOptionIndex", RuntimeOptionKey.class), key).asInt();
        VMError.guarantee(index == IsolateArgumentParser.getHostedOptionIndex(option), "Isolate option index mismatch for %s", option.getName());
    }

    private static JavaConstant guestOptionKey(OptionKey<?> key) {
        OptionDescriptor descriptor = key.loadDescriptor();
        VMError.guarantee(descriptor != null, "Missing descriptor for runtime option %s", key);
        var field = JVMCIReflectionUtil.getUniqueDeclaredField(GuestAccess.get().lookupType(descriptor.getDeclaringClass()), descriptor.getFieldName());
        return guestOptionKey(field, key);
    }

    private static JavaConstant guestOptionKey(ResolvedJavaField field, OptionKey<?> option) {
        GuestAccess guest = GuestAccess.get();
        field.getDeclaringClass().initialize();
        JavaConstant key = guest.getProviders().getConstantReflection().readFieldValue(field, null);
        var getName = guest.lookupMethod(guest.lookupType(OptionKey.class), "getName");
        String name = guest.asHostString(guest.invoke(getName, key));
        VMError.guarantee(option.getName().equals(name), "Guest option %s differs from %s", name, option.getName());
        return key;
    }
}
