/*
 * Copyright (c) 2015, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.jdk.localization;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListResourceBundle;
import java.util.Locale;
import java.util.MissingResourceException;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;
import java.util.spi.LocaleServiceProvider;
import java.util.spi.ResourceBundleControlProvider;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;

import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.ClassLoaderSupport;
import com.oracle.svm.core.FutureDefaultsOptions;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.Resources;
import com.oracle.svm.core.jdk.localization.BundleContentSubstitutedLocalizationSupport;
import com.oracle.svm.core.jdk.localization.DefaultCharsetSingleton;
import com.oracle.svm.core.jdk.localization.LanguageTagSet;
import com.oracle.svm.core.jdk.localization.LocalizationSupport;
import com.oracle.svm.core.meta.MethodRefSupport;
import com.oracle.svm.core.util.HostedStringDeduplication;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.meta.MethodRef;
import com.oracle.svm.hosted.FeatureImpl;
import com.oracle.svm.hosted.FeatureImpl.AfterRegistrationAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.ImageClassLoader;
import com.oracle.svm.hosted.NativeImageClassLoaderSupport;
import com.oracle.svm.hosted.ResourcesFeature;
import com.oracle.svm.hosted.imagelayer.SVMImageSingletonWriter;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.option.LayerVerifiedOption;
import com.oracle.svm.shared.option.LayerVerifiedOption.Kind;
import com.oracle.svm.shared.option.LayerVerifiedOption.Severity;
import com.oracle.svm.shared.singletons.ImageSingletonLoader;
import com.oracle.svm.shared.singletons.ImageSingletonWriter;
import com.oracle.svm.shared.singletons.LayeredPersistFlags;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.BuildtimeAccessOnly;
import com.oracle.svm.shared.singletons.traits.LayeredCallbacksSingletonTrait;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonLayeredCallbacksSupplier;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.JVMCIRuntimeClassInitializationSupport;
import com.oracle.svm.util.LocaleUtil;
import com.oracle.svm.util.dynamicaccess.JVMCIAccessCondition;
import com.oracle.svm.util.dynamicaccess.JVMCIRegistrationSupport;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.NodePlugin;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionStability;
import jdk.graal.compiler.options.OptionType;
import jdk.graal.compiler.vmaccess.VMAccess;
import jdk.internal.access.SharedSecrets;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import sun.util.locale.provider.BreakIteratorProviderImpl;
import sun.util.locale.provider.CalendarDataProviderImpl;
import sun.util.locale.provider.CalendarNameProviderImpl;
import sun.util.locale.provider.CalendarProviderImpl;
import sun.util.locale.provider.CollatorProviderImpl;
import sun.util.locale.provider.CurrencyNameProviderImpl;
import sun.util.locale.provider.DateFormatProviderImpl;
import sun.util.locale.provider.DateFormatSymbolsProviderImpl;
import sun.util.locale.provider.DecimalFormatSymbolsProviderImpl;
import sun.util.locale.provider.JavaTimeDateTimePatternImpl;
import sun.util.locale.provider.LocaleNameProviderImpl;
import sun.util.locale.provider.LocaleProviderAdapter;
import sun.util.locale.provider.NumberFormatProviderImpl;
import sun.util.locale.provider.TimeZoneNameProviderImpl;

/**
 * LocalizationFeature is the core class of SVM localization support. It contains all the options
 * that can be used to configure how localization in the resulting image should work. One can
 * specify what charsets, locales and resource bundles should be accessible. The runtime data for
 * localization is stored in an image singleton of type {@link LocalizationSupport} or its subtype.
 *
 * In case of ResourceBundles, the approach relies on the original JVM implementation. This approach
 * is consistent by design, which solves compatibility issues and reduces maintenance overhead.
 * Unfortunately, the default way of storing bundle data in getContents methods, see
 * {@code sun.text.resources.FormatData} for example, is not very AOT friendly. Compiling these
 * methods is time-consuming and results in a bloated image (183 MB HelloWorld with all locales).
 * Therefore, the bundle content itself is again stored in the image heap by default.
 *
 * @author d-kozak
 * @see LocalizationSupport
 * @see BundleContentSubstitutedLocalizationSupport
 */
@AutomaticallyRegisteredFeature
@SingletonTraits(access = BuildtimeAccessOnly.class, layeredCallbacks = LocalizationFeature.LayeredCallbacks.class)
public class LocalizationFeature implements InternalFeature {

    /**
     * Locales required by default in Java.
     * 
     * @see Locale#getAvailableLocales()
     */
    private static final Locale[] MINIMAL_LOCALES = new Locale[]{Locale.ROOT, Locale.ENGLISH, Locale.US};

    private final boolean substituteLoadLookup = Options.LocalizationSubstituteLoadLookup.getValue();

    protected final boolean trace = Options.TraceLocalizationFeature.getValue();

    private final ForkJoinPool compressionPool = Options.LocalizationCompressInParallel.getValue() ? ForkJoinPool.commonPool() : null;

    private Charset defaultCharset;

    protected EconomicSet<Locale> allLocales;

    protected LocalizationSupport support;

    /** The runtime tables live in the VM which owns the image heap. */
    private JavaConstant runtimeSupport;

    private Function<String, Class<?>> findClassByName;

    private BeforeAnalysisAccessImpl analysisAccess;

    private Set<Integer> priorRegisteredBundleTypeIds = Set.of();

    @Platforms(Platform.HOSTED_ONLY.class) private ImageClassLoader imageClassLoader;

    public static class Options {
        @Option(help = "Comma separated list of bundles to be included into the image.", type = OptionType.User)//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> IncludeResourceBundles = new HostedOptionKey<>(
                        AccumulatingLocatableMultiOptionValue.Strings.buildWithCommaDelimiter());

        @Option(help = "Make all hosted charsets available at run time", stability = OptionStability.STABLE)//
        public static final HostedOptionKey<Boolean> AddAllCharsets = new HostedOptionKey<>(false);

        @Option(help = "Default locale of the image, by the default it is the same as the default locale of the image builder.", type = OptionType.User, //
                        deprecated = true, deprecationMessage = "Please switch to using system properties such as '-Duser.country=CH -Duser.language=de'.")//
        public static final HostedOptionKey<String> DefaultLocale = new HostedOptionKey<>(Locale.getDefault().toLanguageTag());

        @Option(help = "Default charset of the image, by the default it is the same as the default charset of the image builder.", type = OptionType.User)//
        public static final HostedOptionKey<String> DefaultCharset = new HostedOptionKey<>(Charset.defaultCharset().name());

        @Option(help = "Comma separated list of locales to be included into the image. The default locale is included in the list automatically if not present.", type = OptionType.User, stability = OptionStability.STABLE)//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> IncludeLocales = new HostedOptionKey<>(
                        AccumulatingLocatableMultiOptionValue.Strings.buildWithCommaDelimiter());

        @Option(help = "Make all hosted locales available at run time.", type = OptionType.User)//
        public static final HostedOptionKey<Boolean> IncludeAllLocales = new HostedOptionKey<>(false);

        @Option(help = "Optimize the resource bundle lookup using a simple map.", type = OptionType.User, //
                        deprecated = true, deprecationMessage = "It no longer has any effect, and no replacement is available.")//
        public static final HostedOptionKey<Boolean> LocalizationOptimizedMode = new HostedOptionKey<>(false);

        @LayerVerifiedOption(kind = Kind.Changed, severity = Severity.Error, positional = false, message = "Changing LocalizationSubstituteLoadLookup between image layers is not supported (GR-80901).")//
        @Option(help = "Store the resource bundle content more efficiently in the fallback mode.", type = OptionType.User)//
        public static final HostedOptionKey<Boolean> LocalizationSubstituteLoadLookup = new HostedOptionKey<>(true);

        @Option(help = "Regular expressions matching which bundles should be compressed.", type = OptionType.User, //
                        deprecated = true, deprecationMessage = "It no longer has any effect, and no replacement is available.")//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> LocalizationCompressBundles = new HostedOptionKey<>(AccumulatingLocatableMultiOptionValue.Strings.build());

        @Option(help = "Compress the bundles in parallel.", type = OptionType.Expert)//
        public static final HostedOptionKey<Boolean> LocalizationCompressInParallel = new HostedOptionKey<>(true);

        @Option(help = "When enabled, localization feature details are printed.", type = OptionType.Debug)//
        public static final HostedOptionKey<Boolean> TraceLocalizationFeature = new HostedOptionKey<>(false);
    }

    /**
     * Many subclasses of {@link Charset} initialize encoding and decoding tables lazily. They all
     * follow the same pattern: the methods "initc2b" and/or "initb2c" perform the initialization,
     * and then set a field "c2bInitialized" or "b2cInitialized" to true. We run the initialization
     * eagerly by creating an encoder and decoder during image generation in
     * {@link LocalizationFeature#addCharset}. So we know that the "init*" methods do nothing, and
     * we replace calls to them with nothing, i.e, remove calls to them.
     *
     * We could do all this with individual {@link Substitute method substitutions}, but it would
     * require a lot of substitution methods that all look the same.
     */
    public static final class CharsetNodePlugin implements NodePlugin {

        @Override
        public boolean handleInvoke(GraphBuilderContext b, ResolvedJavaMethod method, ValueNode[] args) {
            if ((method.getName().equals("initc2b") || method.getName().equals("initb2c")) &&
                            b.getMetaAccess().lookupJavaType(Charset.class).isAssignableFrom(method.getDeclaringClass())) {

                /*
                 * Verify that the "*Initialized" field corresponding with the method was set to
                 * true, i.e., that initialization was done eagerly.
                 */
                ResolvedJavaType charsetType = method.getDeclaringClass();
                ResolvedJavaField initializedField = findStaticField(charsetType, method.getName().substring(4, 7) + "Initialized");
                if (!b.getConstantReflection().readFieldValue(initializedField, null).asBoolean()) {
                    String charsetName = charsetType.getUnqualifiedName();
                    try {
                        Charset charset = Charset.forName(charsetName);
                        addCharset(charset);
                    } catch (UnsupportedCharsetException e) {
                        throw VMError.shouldNotReachHere("Could not find non-initialized charset " + charsetType.getSourceFileName(), e);
                    }
                }

                /* We "handled" the method invocation by doing nothing. */
                return true;
            }
            return false;
        }

        private static ResolvedJavaField findStaticField(ResolvedJavaType declaringClass, String name) {
            for (ResolvedJavaField field : declaringClass.getStaticFields()) {
                if (field.getName().equals(name)) {
                    return field;
                }
            }
            throw VMError.shouldNotReachHereUnexpectedInput(name); // ExcludeFromJacocoGeneratedReport
        }
    }

    @Override
    public void onRegistration(OnRegistrationAccess access) {
        ImageSingletons.add(LocalizationFeature.class, this);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        findClassByName = access::findClassByName;
        allLocales = processLocalesOption();
        if (Options.DefaultLocale.hasBeenSet()) {
            LogUtils.warning("Option %s is deprecated and has no effect. The program's default locale is determined at run-time. " +
                            "Use %s and %s to manage the locales included in the image.%n",
                            Options.DefaultLocale.getName(), Options.IncludeLocales.getName(), Options.IncludeAllLocales.getName());
        }
        String defaultCharsetOptionValue = Options.DefaultCharset.getValue();
        try {
            defaultCharset = Charset.forName(defaultCharsetOptionValue);
            VMError.guarantee(defaultCharset.name().equals(defaultCharsetOptionValue), "Failed to locate charset %s, instead %s was provided", defaultCharsetOptionValue, defaultCharset.name());
        } catch (IllegalCharsetNameException | UnsupportedCharsetException ex) {
            throw UserError.abort(ex, "Invalid default charset %s", defaultCharsetOptionValue);
        }
        if (ImageLayerBuildingSupport.lastImageBuild()) {
            ImageSingletons.add(DefaultCharsetSingleton.class, new DefaultCharsetSingleton(defaultCharset));
        }
        if (substituteLoadLookup) {
            BundleContentSubstitutedLocalizationSupport bundleContentSubstitutedLocalizationSupport = new BundleContentSubstitutedLocalizationSupport(allLocales, compressionPool);
            support = bundleContentSubstitutedLocalizationSupport;
            ImageSingletons.add(BundleContentSubstitutedLocalizationSupport.class, bundleContentSubstitutedLocalizationSupport);
        } else {
            support = new LocalizationSupport(allLocales);
            ImageSingletons.add(LocalizationSupport.class, support);
        }

        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var install = guest.lookupMethod(guest.lookupType(LocalizationSupport.class), "install", String[].class, String.class, boolean.class, boolean.class);
            String[] tags = Arrays.stream(support.allLocales).map(Locale::toLanguageTag).toArray(String[]::new);
            runtimeSupport = guest.invokeStatic(install, guest.asGuestStringArray(tags), guest.asGuestString(defaultCharset.name()),
                            JavaConstant.forBoolean(substituteLoadLookup), JavaConstant.forBoolean(ImageLayerBuildingSupport.lastImageBuild()));
        } else {
            runtimeSupport = guest.getSnippetReflection().forObject(support);
        }
        addCharsets();
        this.imageClassLoader = ((AfterRegistrationAccessImpl) access).getImageClassLoader();
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        String reason = "All ResourceBundleControlProvider that are registered as services end up as objects in the image heap, and are therefore registered to be initialized at image build time";
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var providers = guest.lookupMethod(guest.lookupType(LocalizationSupport.class), "bundleControlProviderTypes");
            for (var provider : guest.asResolvedJavaTypes(guest.invokeStatic(providers))) {
                JVMCIRuntimeClassInitializationSupport.singleton().initializeAtBuildTime(provider, reason);
            }
        } else {
            ServiceLoader.load(ResourceBundleControlProvider.class).stream()
                            .forEach(provider -> JVMCIRuntimeClassInitializationSupport.singleton().initializeAtBuildTime(guest.lookupType(provider.type()), reason));
        }
    }

    private static final List<String> PROVIDER_ADAPTERS = Arrays.asList(
                    "sun.util.locale.provider.SPILocaleProviderAdapter",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$BreakIteratorProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$CollatorProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$DateFormatProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$DateFormatSymbolsProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$NumberFormatProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$CalendarDataProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$CalendarNameProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$CurrencyNameProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$LocaleNameProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$TimeZoneNameProviderDelegate",
                    "sun.util.locale.provider.SPILocaleProviderAdapter$DecimalFormatSymbolsProviderDelegate",
                    "sun.util.locale.provider.FallbackLocaleProviderAdapter",
                    "sun.util.locale.provider.HostLocaleProviderAdapter",
                    "sun.util.locale.provider.JRELocaleProviderAdapter",
                    "sun.util.cldr.CLDRLocaleProviderAdapter");

    public static void registerLocaleProviderAdapters() {
        VMAccess vmAccess = GuestAccess.get();
        for (String providerAdapter : PROVIDER_ADAPTERS) {
            try {
                ResolvedJavaType resolvedJavaType = vmAccess.lookupAppClassLoaderType(providerAdapter);
                JVMCIRuntimeReflection.register(resolvedJavaType);
                JVMCIRuntimeReflection.registerForReflectiveInstantiation(resolvedJavaType);
            } catch (Exception e) {
                VMError.shouldNotReachHere(e);
            }
        }
    }

    private static final String SERVICE_RESOURCE_PREFIX = "META-INF/services/";

    private static final List<Class<? extends LocaleServiceProvider>> LOCALE_SERVICE_PROVIDER_CLASSES = getLocaleServiceProviderClasses();

    private static List<Class<? extends LocaleServiceProvider>> getLocaleServiceProviderClasses() {
        return Arrays.stream(LocaleProviderAdapter.class.getDeclaredMethods())
                        .filter(method -> method.getParameterCount() == 0)
                        .map(Method::getReturnType)
                        .filter(LocaleServiceProvider.class::isAssignableFrom)
                        .<Class<? extends LocaleServiceProvider>> map(LocalizationFeature::asLocaleServiceProviderClass)
                        .distinct()
                        .toList();
    }

    private static Class<? extends LocaleServiceProvider> asLocaleServiceProviderClass(Class<?> providerClass) {
        return providerClass.asSubclass(LocaleServiceProvider.class);
    }

    private static void registerNegativeLocaleServiceProviderQueries(ClassLoader applicationClassLoader) {
        for (Class<? extends LocaleServiceProvider> providerClass : LOCALE_SERVICE_PROVIDER_CLASSES) {
            Resources.currentLayer().registerNegativeQuery(applicationClassLoader, null, SERVICE_RESOURCE_PREFIX + providerClass.getName());
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        var access = (BeforeAnalysisAccessImpl) a;
        analysisAccess = access;
        addResourceBundles();
        if (substituteLoadLookup) {
            /* Directly constructed bundles need no explicit resource bundle registration. */
            access.registerSubtypeReachabilityHandler((_, subtype) -> {
                AnalysisType bundleType = (AnalysisType) subtype;
                if (!Modifier.isAbstract(bundleType.getModifiers()) && !priorRegisteredBundleTypeIds.contains(bundleType.getId())) {
                    // A prepared subclass can make its uninstantiated superclass reachable.
                    bundleType.registerInstantiatedCallback(_ -> prepareBundleGetter(bundleType));
                }
            }, GuestAccess.get().lookupType(ListResourceBundle.class));
        }
        /*
         * Static @Stable fields initialized in static initializers of build-time initialized
         * classes.
         */
        GuestAccess guest = GuestAccess.get();
        access.allowStableFieldFoldingBeforeAnalysis(JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType("sun.util.locale.BaseLocale"), "constantBaseLocales"));
        access.allowStableFieldFoldingBeforeAnalysis(JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType("java.lang.CharacterDataLatin1"), "sharpsMap"));

        if (FutureDefaultsOptions.resourceBundlesInitializedAtRunTime()) {
            a.registerReachabilityHandler(callbackAccess -> {
                registerLocaleProviderAdapters();
                registerNegativeLocaleServiceProviderQueries(((FeatureImpl.DuringAnalysisAccessImpl) callbackAccess).getApplicationClassLoader());
            }, LocaleProviderAdapter.class);
        } else if (!guest.isFullyIsolated()) {
            registerLanguageTagSets(a);
        }
    }

    /*
     * The JDK providers only query their final tag sets. Preserve exactly the tags of each
     * provider, including fallback tags. Equal sets can share one sorted image array even when
     * different provider categories populated them independently.
     */
    @SuppressWarnings("unchecked")
    private static void registerLanguageTagSets(BeforeAnalysisAccess access) {
        var snapshots = new ConcurrentHashMap<Set<String>, LanguageTagSet>();
        for (Class<?> provider : List.of(BreakIteratorProviderImpl.class, CalendarDataProviderImpl.class, CalendarNameProviderImpl.class, CalendarProviderImpl.class,
                        CollatorProviderImpl.class, CurrencyNameProviderImpl.class, DateFormatProviderImpl.class, DateFormatSymbolsProviderImpl.class, DecimalFormatSymbolsProviderImpl.class,
                        JavaTimeDateTimePatternImpl.class, LocaleNameProviderImpl.class, NumberFormatProviderImpl.class, TimeZoneNameProviderImpl.class)) {
            access.registerFieldValueTransformer(ReflectionUtil.lookupField(provider, "langtags"), (receiver, value) -> {
                if (value == null) {
                    return null;
                }
                return snapshots.computeIfAbsent((Set<String>) value, LanguageTagSet::new);
            });
        }
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        analysisAccess = null;
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        if (substituteLoadLookup) {
            GuestAccess guest = GuestAccess.get();
            var finish = guest.lookupMethod(guest.lookupType(BundleContentSubstitutedLocalizationSupport.class), "finishBundleGetters");
            ((FeatureImpl.CompilationAccessImpl) access).registerAsImmutable(guest.invoke(finish, runtimeSupport));
        }
    }

    private void prepareBundleGetter(AnalysisType type) {
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType owner = guest.lookupType(BundleContentSubstitutedLocalizationSupport.class);
        JavaConstant clazz = JVMCIReflectionUtil.asReflectionConstant(guest, type);
        JavaConstant method = guest.invoke(guest.lookupMethod(owner, "findUnpreparedBundleGetter", Class.class), runtimeSupport, clazz);
        if (method.isNonNull()) {
            var getter = analysisAccess.getUniverse().lookup(guest.asResolvedJavaMethod(method));
            analysisAccess.registerAsRoot(getter, true, "Invoked non-virtually for an unprepared resource bundle");
            var install = guest.lookupMethod(owner, "installBundleGetter", Class.class, MethodRef.class);
            guest.invoke(install, runtimeSupport, clazz, MethodRefSupport.createGuestMethodRef(getter));
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private static EconomicSet<Locale> processLocalesOption() {
        EconomicSet<Locale> locales = EconomicSet.create();
        if (Options.IncludeAllLocales.getValue()) {
            locales.addAll(Arrays.asList(Locale.getAvailableLocales()));
            /* Fallthrough to also allow adding custom locales */
        } else {
            locales.addAll(Arrays.asList(MINIMAL_LOCALES));
        }
        List<String> invalid = new ArrayList<>();
        for (String tag : Options.IncludeLocales.getValue().values()) {
            Locale locale = LocaleUtil.parseLocaleFromTag(tag);
            if (locale != null) {
                locales.add(locale);
            } else {
                invalid.add(tag);
            }
        }
        if (!invalid.isEmpty()) {
            throw UserError.abort("Invalid locales specified: %s", invalid);
        }
        return locales;
    }

    /**
     * The JDK performs dynamic lookup of charsets by name, which leads to dynamic class loading. We
     * cannot do that, because we need to know all classes ahead of time to perform our static
     * analysis. Therefore, we load and register all standard charsets here. Features that require
     * more than this can add additional charsets.
     */
    @Platforms(Platform.HOSTED_ONLY.class)
    private void addCharsets() {
        if (Options.AddAllCharsets.getValue()) {
            // Enumerating charsets initializes providers and can retain their tables in the image.
            for (Charset c : Charset.availableCharsets().values()) {
                addCharset(c);
            }
        } else {
            addCharset(defaultCharset);
            addCharset(StandardCharsets.US_ASCII);
            addCharset(StandardCharsets.ISO_8859_1);
            addCharset(StandardCharsets.UTF_8);
            addCharset(StandardCharsets.UTF_16BE);
            addCharset(StandardCharsets.UTF_16LE);
            addCharset(StandardCharsets.UTF_16);
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public static void addCharset(Charset charset) {
        LocalizationFeature feature = ImageSingletons.lookup(LocalizationFeature.class);
        feature.support.addCharset(charset);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var add = guest.lookupMethod(guest.lookupType(LocalizationSupport.class), "addCharsetByName", String.class);
            guest.invoke(add, feature.runtimeSupport, guest.asGuestString(charset.name()));
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    protected void addResourceBundles() {
        support.forEachJDKBundle(this::prepareJDKBundle, (baseName, locale) -> prepareNegativeBundle(AccessCondition.unconditional(), baseName, locale, true));
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated() && substituteLoadLookup) {
            var prepare = guest.lookupMethod(guest.lookupType(BundleContentSubstitutedLocalizationSupport.class), "prepareLocaleData");
            guest.invoke(prepare, runtimeSupport);
        }

        if (!substituteLoadLookup) {
            /*
             * No eager loading of bundle content, so we need to include the
             * `sun.text.resources.FormatData` bundle supplement as well.
             */
            prepareBundle(AccessCondition.unconditional(), "sun.text.resources.JavaTimeSupplementary");
        }

        final String[] alwaysRegisteredResourceBundles = new String[]{
                        "sun.util.logging.resources.logging"
        };
        for (String bundleName : alwaysRegisteredResourceBundles) {
            prepareBundle(AccessCondition.unconditional(), bundleName);
        }

        for (String bundleName : Options.IncludeResourceBundles.getValue().values()) {
            processRequestedBundle(bundleName);
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void processRequestedBundle(String input) {
        int splitIndex = input.indexOf('_');
        boolean specificLocaleRequested = splitIndex != -1;
        if (specificLocaleRequested) {
            Locale locale = splitIndex + 1 < input.length() ? LocaleUtil.parseLocaleFromTag(input.substring(splitIndex + 1)) : Locale.ROOT;
            if (locale != null) {
                /* Get rid of locale specific suffix. */
                String baseName = input.substring(0, splitIndex);
                EconomicSet<Locale> set = EconomicSet.create();
                set.add(locale);
                prepareBundle(AccessCondition.unconditional(), baseName, set);
                return;
            } else {
                trace("Cannot parse wanted locale " + input.substring(splitIndex + 1) + ", default will be used instead.");
            }
        }
        prepareBundle(AccessCondition.unconditional(), input, allLocales);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void prepareClassResourceBundle(String basename, String className) {
        if (GuestAccess.get().isFullyIsolated()) {
            ResolvedJavaType type = GuestClassQueries.typeForName(className).get();
            if (type != null) {
                UserError.guarantee(GuestAccess.get().lookupType(ResourceBundle.class).isAssignableFrom(type), "%s is not a subclass of ResourceBundle", className);
                registerBundleLookup(AccessCondition.unconditional(), basename, false);
                support.registerRequiredReflectionAndResourcesForBundle(basename, Set.of(), false);
                registerGuestBundleClass(AccessCondition.unconditional(), false, type);
            }
            return;
        }
        Class<?> bundleClass = findClassByName.apply(className);
        if (bundleClass == null) {
            /* Unknown classes are ignored */
            return;
        }
        UserError.guarantee(ResourceBundle.class.isAssignableFrom(bundleClass), "%s is not a subclass of ResourceBundle", bundleClass.getName());
        trace("Adding class based resource bundle: " + className + " " + bundleClass);
        support.registerRequiredReflectionAndResourcesForBundle(basename, Set.of(), false);
        support.prepareClassResourceBundle(basename, bundleClass);
        prepareAdditionalBundle(bundleClass, bundleClass.getName(), true);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void prepareBundle(AccessCondition condition, String baseName) {
        prepareBundle(condition, baseName, false);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void prepareBundle(AccessCondition condition, String baseName, boolean preserved) {
        prepareBundle(condition, baseName, allLocales, preserved);
    }

    private static final String[] RESOURCE_EXTENSION_PREFIXES = new String[]{
                    "sun.text.resources.cldr",
                    "sun.util.resources.cldr",
                    "sun.text.resources",
                    "sun.util.resources"
    };

    @Platforms(Platform.HOSTED_ONLY.class)
    public void prepareBundle(AccessCondition condition, String baseName, Iterable<Locale> wantedLocales) {
        prepareBundle(condition, baseName, wantedLocales, false);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void prepareBundle(AccessCondition condition, String baseName, Iterable<Locale> wantedLocales, boolean preserved) {
        prepareBundleInternal(condition, baseName, wantedLocales, preserved);

        String alternativeBundleName = null;
        for (String resourceExtensionPrefix : RESOURCE_EXTENSION_PREFIXES) {
            if (baseName.startsWith(resourceExtensionPrefix) && !baseName.startsWith(resourceExtensionPrefix + ".ext")) {
                alternativeBundleName = baseName.replace(resourceExtensionPrefix, resourceExtensionPrefix + ".ext");
                break;
            }
        }
        if (alternativeBundleName != null) {
            prepareBundleInternal(condition, alternativeBundleName, wantedLocales, preserved);
        }
    }

    private void registerBundleLookup(AccessCondition condition, String baseName, boolean preserved) {
        support.registerBundleLookup(condition, baseName, preserved);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var register = guest.lookupMethod(guest.lookupType(LocalizationSupport.class), "registerBundleLookup", Class.class, boolean.class, String.class, boolean.class);
            guest.invoke(register, runtimeSupport, JVMCIReflectionUtil.asReflectionConstant(guest, JVMCIAccessCondition.getType(condition)),
                            JavaConstant.forBoolean(JVMCIAccessCondition.isRuntimeChecked(condition)), HostedStringDeduplication.singleton().deduplicateGuestString(baseName),
                            JavaConstant.forBoolean(preserved));
        }
    }

    private void prepareAdditionalBundle(Class<?> clazz, String name, boolean delayed) {
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated() && substituteLoadLookup) {
            prepareAdditionalBundle(guest.lookupType(clazz), name, delayed);
        }
    }

    private void prepareAdditionalBundle(ResolvedJavaType type, String name, boolean delayed) {
        GuestAccess guest = GuestAccess.get();
        var register = guest.lookupMethod(guest.lookupType(BundleContentSubstitutedLocalizationSupport.class), "prepareAdditionalBundle", Class.class, String.class, boolean.class);
        guest.invoke(register, runtimeSupport, JVMCIReflectionUtil.asReflectionConstant(guest, type), name == null ? JavaConstant.NULL_POINTER : guest.asGuestString(name),
                        JavaConstant.forBoolean(delayed));
    }

    private void registerGuestBundleClass(AccessCondition condition, boolean preserved, ResolvedJavaType type) {
        var reflection = JVMCIRegistrationSupport.forReflection();
        // Registering the type also covers the negative lookup for a missing nullary constructor.
        reflection.register(condition, preserved, type);
        ResolvedJavaMethod constructor = GuestClassQueries.declaredConstructor(type);
        if (constructor != null) {
            reflection.register(condition, preserved, constructor);
            if (substituteLoadLookup) {
                prepareAdditionalBundle(type, type.toClassName(), true);
            }
        }
    }

    /**
     * Loading a class-based bundle runs guest code. Even platform bundles belong to the guest
     * JDK and may be absent from the compiled builder. Register each candidate class and its
     * properties fallback against the guest image modules.
     */
    private void prepareGuestBundle(AccessCondition condition, String baseName, Iterable<Locale> wantedLocales, boolean preserved) {
        int separator = baseName.indexOf(':');
        String name = baseName.substring(separator + 1).replace('/', '.');
        String moduleName;
        if (separator >= 0) {
            moduleName = baseName.substring(0, separator);
            if (NativeImageClassLoaderSupport.ALL_UNNAMED.equals(moduleName)) {
                moduleName = null;
                baseName = name;
            }
        } else {
            String packageName = name.substring(0, Math.max(0, name.lastIndexOf('.')));
            moduleName = imageClassLoader.guestModuleForPackage(packageName).orElse(null);
        }

        registerBundleLookup(condition, baseName, preserved);
        var reflection = JVMCIRegistrationSupport.forReflection();
        var bundleType = GuestAccess.get().lookupType(ResourceBundle.class);
        support.registerRequiredReflectionAndResourcesForBundle(name, Set.of(), false);
        Set<String> candidates = new LinkedHashSet<>();
        for (Locale locale : wantedLocales) {
            for (Locale candidate : support.control.getCandidateLocales(name, locale)) {
                candidates.add(support.control.toBundleName(name, candidate));
            }
        }
        for (String candidate : candidates) {
            reflection.registerClassLookup(condition, preserved, candidate);
            ResolvedJavaType type = GuestClassQueries.typeForName(candidate).get();
            if (type != null && Objects.equals(moduleName, JVMCIReflectionUtil.getModule(type).getName()) && bundleType.isAssignableFrom(type)) {
                registerGuestBundleClass(condition, preserved, type);
            }
            String path = support.control.toResourceName(candidate, "properties");
            ResourcesFeature.registerModuleResource(condition, preserved, moduleName, path, "Added for PropertyResourceBundle: " + name);
        }
    }

    private void prepareBundleInternal(AccessCondition condition, String baseName, Iterable<Locale> wantedLocales, boolean preserved) {
        if (GuestAccess.get().isFullyIsolated()) {
            prepareGuestBundle(condition, baseName, wantedLocales, preserved);
            return;
        }
        boolean somethingFound = false;
        for (Locale locale : wantedLocales) {
            registerBundleLookup(condition, baseName, preserved);
            List<ResourceBundle> resourceBundle;
            try {
                resourceBundle = ImageSingletons.lookup(ClassLoaderSupport.class).getResourceBundle(baseName, locale);
            } catch (MissingResourceException mre) {
                for (Locale candidateLocale : support.control.getCandidateLocales(baseName, locale)) {
                    prepareNegativeBundle(condition, baseName, candidateLocale, false);
                }
                continue;
            }
            somethingFound |= !resourceBundle.isEmpty();
            for (ResourceBundle bundle : resourceBundle) {
                prepareBundle(condition, baseName, bundle, locale, false);
            }
        }

        if (!somethingFound) {
            /*
             * Try non-compliant class-based bundles. These bundles can't be looked up by the normal
             * ResourceBundle lookup process, e.g. because they don't have default constructors.
             */
            Class<?> clazz = findClassByName.apply(baseName);
            if (clazz != null && ResourceBundle.class.isAssignableFrom(clazz)) {
                trace("Found non-compliant class-based bundle " + clazz);
                try {
                    support.prepareNonCompliant(clazz);
                    prepareAdditionalBundle(clazz, null, true);
                    somethingFound = true;
                } catch (ReflectiveOperationException e) {
                    /*
                     * The bundle does not implement the getContents method, so they cannot be
                     * stored as a DelayedBundle.
                     */
                }
            }
        }

        if (!somethingFound) {
            String errorMessage = "The bundle named: " + baseName + ", has not been found. " +
                            "If the bundle is part of a module, verify the bundle name is a fully qualified class name. Otherwise " +
                            "verify the bundle path is accessible in the classpath.";
            trace(errorMessage);
            prepareNegativeBundle(condition, baseName, Locale.ROOT, false);
            for (Locale locale : wantedLocales) {
                prepareNegativeBundle(condition, baseName, Locale.of(locale.getLanguage()), false);
            }
            for (Locale locale : wantedLocales) {
                if (!locale.getCountry().isEmpty()) {
                    prepareNegativeBundle(condition, baseName, locale, false);
                }
            }
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    protected void prepareNegativeBundle(AccessCondition condition, String baseName, Locale locale, boolean jdkBundle) {
        registerBundleLookup(condition, baseName, false);
        support.registerRequiredReflectionAndResourcesForBundleAndLocale(baseName, locale, jdkBundle);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    protected void prepareJDKBundle(ResourceBundle bundle, Locale locale) {
        String baseName = bundle.getBaseBundleName();
        prepareBundle(AccessCondition.unconditional(), baseName, bundle, locale, true);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void prepareBundle(AccessCondition condition, String bundleName, ResourceBundle bundle, Locale locale, boolean jdkBundle) {
        trace("Adding bundle " + bundleName + ", locale " + locale + " with condition " + condition);
        /*
         * Ensure that the bundle contents are loaded. We need to walk the whole bundle parent chain
         * down to the root.
         */
        for (ResourceBundle cur = bundle; cur != null; cur = SharedSecrets.getJavaUtilResourceBundleAccess().getParent(cur)) {
            prepareBundleForLocale(bundleName, cur, cur.getLocale(), jdkBundle);
        }
        // The requested locale can be more specific than the actual bundle locale.
        prepareBundleForLocale(bundleName, bundle, locale, jdkBundle);
    }

    private void prepareBundleForLocale(String bundleName, ResourceBundle bundle, Locale locale, boolean jdkBundle) {
        if (GuestAccess.get().isFullyIsolated()) {
            // Only the guest has the original JDK bundle fields. It extracts locale data in
            // prepareLocaleData and the other class-based bundles in prepareAdditionalBundle.
            support.registerBundleMetadata(bundleName, bundle, imageClassLoader::findModule, locale, jdkBundle);
            if (!jdkBundle) {
                prepareAdditionalBundle(bundle.getClass(), support.control.toBundleName(bundleName, locale), false);
            }
        } else {
            support.prepareBundle(bundleName, bundle, imageClassLoader::findModule, locale, jdkBundle);
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    protected void trace(String msg) {
        if (trace) {
            System.out.println(msg);
        }
    }

    static class LayeredCallbacks extends SingletonLayeredCallbacksSupplier {
        @Override
        public LayeredCallbacksSingletonTrait getLayeredCallbacksTrait() {
            return new LayeredCallbacksSingletonTrait(new SingletonLayeredCallbacks<LocalizationFeature>() {
                @Override
                public LayeredPersistFlags doPersist(ImageSingletonWriter writer, LocalizationFeature singleton) {
                    /* Retain classes with contents or getters from every prior layer, including intermediate layers. */
                    Set<Integer> registeredTypeIds = new HashSet<>(singleton.priorRegisteredBundleTypeIds);
                    if (singleton.substituteLoadLookup) {
                        var bundleSupport = (BundleContentSubstitutedLocalizationSupport) singleton.support;
                        var universe = ((SVMImageSingletonWriter) writer).getHostedUniverse();
                        for (var type : universe.getTypes()) {
                            if (type.getWrapped().isBackedByHostType() && (bundleSupport.isPreparedBundle(type.getJavaClass()) || bundleSupport.hasUnpreparedBundleGetter(type.getJavaClass()))) {
                                registeredTypeIds.add(type.getWrapped().getId());
                            }
                        }
                    }
                    writer.writeIntList("registeredBundleTypeIds", registeredTypeIds.stream().sorted().toList());
                    return LayeredPersistFlags.CALLBACK_ON_REGISTRATION;
                }

                @Override
                public void onSingletonRegistration(ImageSingletonLoader loader, LocalizationFeature singleton) {
                    singleton.priorRegisteredBundleTypeIds = Set.copyOf(loader.readIntList("registeredBundleTypeIds"));
                }
            });
        }
    }
}
