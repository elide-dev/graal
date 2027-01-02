/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.graal.pointsto.ObjectScanner.OtherReason;
import static com.oracle.graal.pointsto.ObjectScanner.ScanReason;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.security.AlgorithmParameterGenerator;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.Provider.Service;
import java.security.SecureRandom;
import java.security.Security;
import java.security.Signature;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertPathValidator;
import java.security.cert.CertStore;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

import javax.crypto.Cipher;
import javax.crypto.KEM;
import javax.crypto.KeyAgreement;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.login.Configuration;

import org.graalvm.collections.EconomicSet;
import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.reports.ReportUtils;
import com.oracle.svm.core.FutureDefaultsOptions;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.OS;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.JNIRegistrationUtil;
import com.oracle.svm.core.jdk.LayeredSecurityProvidersSupport;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.core.jdk.RuntimeSecurityProviderConfiguration;
import com.oracle.svm.hosted.FeatureImpl.BeforeAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.DuringSetupAccessImpl;
import com.oracle.svm.hosted.analysis.Inflation;
import com.oracle.svm.hosted.c.NativeLibraries;
import com.oracle.svm.hosted.jdk.JNIRegistrationSupport;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.GuestCollectionHelper;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.JVMCIRuntimeClassInitializationSupport;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.TypeResult;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeJNIAccess;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeReflection;

import jdk.graal.compiler.options.Option;
import jdk.internal.access.SharedSecrets;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import sun.security.provider.NativePRNG;
import sun.security.x509.OIDMap;

/**
 * <p>
 * This feature automatically registers security providers and their services for reflection and JNI
 * access, ensuring they are available at run time.
 *
 * <p>
 * The feature distinguishes between providers that are initialized at build time and those that are
 * initialized at run time. This distinction is essential because certain providers may perform
 * sensitive operations. Right now, all providers are initialized build-time by default, but that
 * can be changed using <code>--future-defaults=run-time-initialize-security-providers</code>
 *
 * <p>
 * The initialization strategy is:
 * <ul>
 * <li>Build-time Initialization: Most cryptographic infrastructure is initialized at build-time.
 * This includes reflection metadata and service registration.</li>
 * <li>Run-time Initialization: Classes that rely on system resources (e.g., {@code /dev/urandom},
 * keystore passwords, or native Windows libraries) are marked for runtime initialization or the
 * providers (if --future-defaults is used).</li>
 * </ul>
 *
 * <p>
 * This feature is automatically registered, but it can be controlled via the
 * {@code EnableSecurityServicesFeature} option. For debugging or detailed inspection, tracing can
 * be enabled via the {@code TraceSecurityServices} option.
 */

@AutomaticallyRegisteredFeature
public class SecurityServicesFeature extends JNIRegistrationUtil implements InternalFeature {

    public static class Options {
        @Option(help = "Enable automatic registration of security services.")//
        public static final HostedOptionKey<Boolean> EnableSecurityServicesFeature = new HostedOptionKey<>(true);

        @Option(help = "Enable tracing of security services automatic registration.")//
        public static final HostedOptionKey<Boolean> TraceSecurityServices = new HostedOptionKey<>(false);

        @Option(help = "Comma-separated list of additional security service types (fully qualified class names) for automatic registration. Note that these must be JCA compliant.")//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> AdditionalSecurityServiceTypes = new HostedOptionKey<>(
                        AccumulatingLocatableMultiOptionValue.Strings.build());

        @Option(help = "Comma-separated list of additional security provider fully qualified class names to mark as used." +
                        "Note that this option is only necessary if you use custom engine classes not available in JCA that are not JCA compliant.")//
        public static final HostedOptionKey<AccumulatingLocatableMultiOptionValue.Strings> AdditionalSecurityProviders = new HostedOptionKey<>(
                        AccumulatingLocatableMultiOptionValue.Strings.buildWithCommaDelimiter());
    }

    /*
     * The providers names are defined in Java Cryptography Architecture Oracle Providers
     * Documentation:
     * https://docs.oracle.com/javase/8/docs/technotes/guides/security/SunProviders.html
     * https://docs.oracle.com/en/java/javase/11/security/oracle-providers.html
     *
     * The security services names are defined in Java Cryptography Architecture Standard Algorithm
     * Name Documentation:
     * https://docs.oracle.com/javase/8/docs/technotes/guides/security/StandardNames.html.
     * https://docs.oracle.com/en/java/javase/11/docs/specs/security/standard-names.html
     */
    private static final String SECURE_RANDOM_SERVICE = "SecureRandom";
    private static final String SIGNATURE_SERVICE = "Signature";
    private static final String CIPHER_SERVICE = "Cipher";
    private static final String KEY_AGREEMENT_SERVICE = "KeyAgreement";
    private static final String KEM_SERVICE = "KEM";
    private static final String KEY_STORE = "KeyStore";
    private static final String CERTIFICATE_FACTORY = "CertificateFactory";
    private static final String JKS = "JKS";
    private static final String X509 = "X.509";
    private static final String[] emptyStringArray = new String[0];

    /** The list of known service classes defined by the JCA. */
    private static final List<Class<?>> knownServices = List.of(
                    AlgorithmParameterGenerator.class, AlgorithmParameters.class,
                    CertPathBuilder.class, CertPathValidator.class, CertStore.class, CertificateFactory.class,
                    Cipher.class, Configuration.class, KEM.class, KeyAgreement.class, KeyFactory.class,
                    KeyGenerator.class, KeyManagerFactory.class, KeyPairGenerator.class,
                    KeyStore.class, Mac.class, MessageDigest.class, SSLContext.class,
                    SecretKeyFactory.class, SecureRandom.class, Signature.class, TrustManagerFactory.class);

    private static final boolean isMscapiModulePresent = JVMCIReflectionUtil.bootModuleLayer().findModule("jdk.crypto.mscapi").isPresent();

    private ImageClassLoader loader;

    /** Service metadata is immutable on the builder side. The provider stays in its own VM. */
    private record GuestService(JavaConstant provider, String providerName, String type, String algorithm, String className, String supportedKeyClasses) {
    }

    private Map<String, ResolvedJavaType> constructorParameterClasses;
    private ResolvedJavaMethod getSpiClassMethod;
    private Map<String, List<GuestService>> availableServices;
    private final Set<JavaConstant> usedProviders = ConcurrentHashMap.newKeySet();

    /** Providers marked as used by the user. */
    private final EconomicSet<String> manuallyMarkedUsedProviderClassNames = EconomicSet.create();

    // The bootstrap and each application build have independent trace options and reports.
    private final SecurityServicesPrinter printer = new SecurityServicesPrinter();
    private SecurityProviderCache providerCache;
    private JavaConstant guestProviderRegistrations;
    private ResolvedJavaField oidTableField;
    private ResolvedJavaField oidMapField;

    private final ScanReason scanReason = new OtherReason("Manual rescan triggered from " + SecurityServicesFeature.class);

    @Override
    public void afterRegistration(AfterRegistrationAccess a) {
        ModuleSupport.accessPackagesToClass(ModuleSupport.Access.OPEN, getClass(), false, "java.base", "sun.security.x509");
        ModuleSupport.accessPackagesToClass(ModuleSupport.Access.OPEN, getClass(), true, "java.base", "sun.security.ssl");
        ModuleSupport.accessModuleByClass(ModuleSupport.Access.OPEN, getClass(), Security.class);
        JVMCIRuntimeClassInitializationSupport.singleton().initializeAtBuildTime("javax.security.auth.kerberos.KeyTab",
                        "Force initialization of sun.security.krb5.KerberosSecrets.javaxSecurityAuthKerberosAccess");
    }

    @Override
    public void duringSetup(DuringSetupAccess a) {
        if (Options.TraceSecurityServices.getValue()) {
            printer.startTracing();
        }
        DuringSetupAccessImpl access = (DuringSetupAccessImpl) a;
        JVMCIRuntimeClassInitializationSupport rci = JVMCIRuntimeClassInitializationSupport.singleton();
        GuestAccess guest = GuestAccess.get();
        oidTableField = JVMCIReflectionUtil.getUniqueDeclaredField(access.getImageClassLoader().guestTypes.findType("sun.security.util.ObjectIdentifier").getOrFail(), "oidTable");
        oidMapField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(OIDMap.class), "oidMap");
        if (!FutureDefaultsOptions.securityProvidersInitializedAtRunTime()) {
            addManuallyConfiguredUsedProviders(access);
        } else {
            // Provider discovery and the runtime configuration must observe the same JDK and
            // application overrides. Only the layer validation code needs a builder-side copy.
            var accessor = guest.invokeStatic(guest.lookupMethod(guest.lookupType(SharedSecrets.class), "getJavaSecurityPropertiesAccess"));
            var propertiesAccess = guest.lookupType("jdk.internal.access.JavaSecurityPropertiesAccess");
            JavaConstant initialProperties = guest.invoke(guest.lookupMethod(propertiesAccess, "getInitialProperties"), accessor);
            Properties securityProperties;
            if (guest.isFullyIsolated()) {
                securityProperties = new Properties();
                GuestCollectionHelper.forEachMapEntry(initialProperties, (key, value) -> securityProperties.setProperty(guest.asHostString(key), guest.asHostString(value)));
            } else {
                securityProperties = guest.asHostObject(Properties.class, initialProperties);
            }
            List<String> requestedProviders = Options.AdditionalSecurityProviders.getValue().values();
            manuallyMarkedUsedProviderClassNames.addAll(requestedProviders);
            ImageSingletons.add(LayeredSecurityProvidersSupport.class, new LayeredSecurityProvidersSupport(requestedProviders, securityProperties));
            if (ImageLayerBuildingSupport.lastImageBuild()) {
                if (guest.isFullyIsolated()) {
                    installGuestProviderConfiguration(guest, initialProperties);
                } else {
                    ImageSingletons.add(RuntimeSecurityProviderConfiguration.class, new RuntimeSecurityProviderConfiguration(securityProperties));
                }
            }

            /*
             * For the three providers below, their packages are explicitly initialized at build
             * time in JdkInitializationFeature#afterRegistration. This unnecessarily includes them
             * in the build-time initialization, so we need to mark them explicitly for run-time
             * initialization instead.
             */
            rci.initializeAtRunTime("java.security.Security", FutureDefaultsOptions.RUN_TIME_INITIALIZE_SECURITY_PROVIDERS_REASON);
            rci.initializeAtRunTime("sun.security.jca.Providers", FutureDefaultsOptions.RUN_TIME_INITIALIZE_SECURITY_PROVIDERS_REASON);
            rci.initializeAtRunTime("sun.security.provider.certpath.ldap.JdkLDAP", FutureDefaultsOptions.RUN_TIME_INITIALIZE_SECURITY_PROVIDERS_REASON);
            if (guest.isFullyIsolated()) {
                /* Discard providers cached by the separate guest ServiceLoader during the build. */
                rci.initializeAtRunTime("sun.security.jca.ProviderConfig$ProviderLoader", FutureDefaultsOptions.RUN_TIME_INITIALIZE_SECURITY_PROVIDERS_REASON);
            }
        }

        /*
         * The SecureRandom implementations open the /dev/random and /dev/urandom files which are
         * used as sources for entropy. These files are opened in the static initializers.
         */
        rci.initializeAtRunTime(GuestAccess.get().lookupType(NativePRNG.class), "for substitutions");
        rci.initializeAtRunTime(GuestAccess.get().lookupType(NativePRNG.Blocking.class), "for substitutions");
        rci.initializeAtRunTime(GuestAccess.get().lookupType(NativePRNG.NonBlocking.class), "for substitutions");

        rci.initializeAtRunTime(type(access, "sun.security.provider.SeedGenerator"), "for substitutions");
        rci.initializeAtRunTime(type(access, "sun.security.provider.SecureRandom$SeederHolder"), "for substitutions");

        /*
         * sun.security.provider.AbstractDrbg$SeederHolder has a static final EntropySource seeder
         * field that needs to be initialized at run time because it captures the result of
         * SeedGenerator.getSystemEntropy().
         */
        rci.initializeAtRunTime(type(access, "sun.security.provider.AbstractDrbg$SeederHolder"), "for substitutions");
        if (isMscapiModulePresent) {
            /* PRNG.<clinit> creates a Cleaner (see JDK-8210476), which starts its thread. */
            rci.initializeAtRunTime(type(access, "sun.security.mscapi.PRNG"), "for substitutions");
        }
        rci.initializeAtRunTime(type(access, "sun.security.provider.FileInputStreamPool"), "for substitutions");
        /* java.util.UUID$Holder has a static final SecureRandom field. */
        rci.initializeAtRunTime(type(access, "java.util.UUID$Holder"), "for substitutions");

        /* The classes below have a static final SecureRandom field. */
        rci.initializeAtRunTime(type(access, "sun.security.jca.JCAUtil$CachedSecureRandomHolder"), "for substitutions");
        rci.initializeAtRunTime(type(access, "com.sun.crypto.provider.SunJCE$SecureRandomHolder"), "for substitutions");
        optionalType(access, "sun.security.krb5.Confounder").ifPresent(clazz -> rci.initializeAtRunTime(clazz, "for substitutions"));
        optionalType(access, "sun.security.krb5.Config").ifPresent(clazz -> rci.initializeAtRunTime(clazz, "Reset the value of lazily initialized field sun.security.krb5.Config#singleton"));
        if (OS.DARWIN.isCurrent()) {
            optionalType(access, "sun.security.krb5.SCDynamicStoreConfig").ifPresent(clazz -> rci.initializeAtRunTime(clazz, "Loads a dynamic library and installs a native callback"));
        }

        rci.initializeAtRunTime(type(access, "sun.security.jca.JCAUtil"), "JCAUtil.def holds a SecureRandom.");

        /*
         * When SSLContextImpl$DefaultManagersHolder sets-up the TrustManager in its initializer it
         * gets the value of the -Djavax.net.ssl.trustStore and -Djavax.net.ssl.trustStorePassword
         * properties from the build machine. Running its initialization at run time is required to
         * use the run time provided values.
         */
        rci.initializeAtRunTime(type(access, "sun.security.ssl.SSLContextImpl$DefaultManagersHolder"), "for reading properties at run time");

        /*
         * SSL debug logging enabled by javax.net.debug system property is set up during the class
         * initialization.
         */
        rci.initializeAtRunTime(type(access, "sun.security.ssl.SSLLogger"), "for reading properties at run time");
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess a) {
        BeforeAnalysisAccessImpl access = (BeforeAnalysisAccessImpl) a;
        loader = access.getImageClassLoader();

        /* Ensure sun.security.provider.certpath.CertPathHelper.instance is initialized. */
        access.ensureInitialized("java.security.cert.TrustAnchor");
        /*
         * Ensure jdk.internal.access.SharedSecrets.javaxCryptoSpecAccess is initialized before
         * scanning.
         */
        access.ensureInitialized("javax.crypto.spec.SecretKeySpec");
        /*
         * Ensure jdk.internal.access.SharedSecrets.javaxCryptoSealedObjectAccess is initialized
         * before scanning.
         */
        access.ensureInitialized("javax.crypto.SealedObject");

        /*
         * Ensure jdk.internal.access.SharedSecrets.javaSecuritySignatureAccess is initialized
         * before scanning.
         */
        access.ensureInitialized("java.security.Signature");

        /*
         * Ensure all X509Certificate caches are initialized.
         */
        access.ensureInitialized("sun.security.util.AnchorCertificates");

        if (Options.EnableSecurityServicesFeature.getValue()) {
            registerServiceReachabilityHandlers(access);
        }

        if (isPosix()) {
            Optional<ResolvedJavaMethod> optMethodGetUnixInfo = optionalMethod(access, "com.sun.security.auth.module.UnixSystem", "getUnixInfo");
            optMethodGetUnixInfo.ifPresent(m -> {
                access.registerReachabilityHandler(analysisAccess -> linkJaas(analysisAccess), m);
            });
        }

        if (isMscapiModulePresent) {
            access.registerReachabilityHandler(SecurityServicesFeature::registerSunMSCAPIConfig,
                            type(access, "sun.security.mscapi.SunMSCAPI"));
            JNIRegistrationSupport.singleton().addLibraryRegistrationHandler(SecurityServicesFeature::registerSunMSCAPILibraryDependencies);
        }

        var substitutions = ((Inflation) access.getBigBang()).getAnnotationSubstitutionProcessor();
        Predicate<ResolvedJavaType> explicitlyIncluded = type -> manuallyMarkedUsedProviderClassNames.contains(type.toJavaName()) && !substitutions.isDeleted(type);
        if (!FutureDefaultsOptions.securityProvidersInitializedAtRunTime()) {
            providerCache = new SecurityProviderCache(access, explicitlyIncluded, printer.enabled() ? this::traceRemovedProviders : null);
        }
        if (!manuallyMarkedUsedProviderClassNames.isEmpty()) {
            // Explicitly requested providers need JCE verification even when automatic service
            // registration is disabled. Only verify instances installed in the application VM.
            GuestAccess guest = GuestAccess.get();
            access.registerReachabilityHandler(duringAnalysis -> GuestCollectionHelper.forEachArrayElement(installedProviders(guest), provider -> {
                if (explicitlyIncluded.test(guest.getProviders().getMetaAccess().lookupJavaType(provider))) {
                    registerProvider(duringAnalysis, provider);
                }
            }), guest.lookupType(Provider.class));
        }
    }

    private void addManuallyConfiguredUsedProviders(DuringSetupAccessImpl access) {
        for (String value : Options.AdditionalSecurityProviders.getValue().values()) {
            for (String className : value.split(",")) {
                ResolvedJavaType classByName = access.getImageClassLoader().guestTypes.findType(className).get();
                UserError.guarantee(classByName != null,
                                "Manually marked security provider class doesn't exist: %s. Make sure that the class name is correct and that the class is on the image builder classpath.", className);
                trace("Marked provider %s as used", className);
                manuallyMarkedUsedProviderClassNames.add(className);
            }
        }
    }

    private void traceRemovedProviders(List<JavaConstant> removedProviders) {
        if (removedProviders == null || removedProviders.isEmpty()) {
            trace("No security providers have been removed.");
        } else {
            trace("The following security providers were deemed to be unused and removed:");
            printer.indent();
            trace("ProviderName - ProviderClass");
            GuestAccess guest = GuestAccess.get();
            var getName = guest.lookupMethod(guest.lookupType(Provider.class), "getName");
            for (JavaConstant provider : removedProviders) {
                trace("%s - %s", guest.asHostString(guest.invoke(getName, provider)), guest.getProviders().getMetaAccess().lookupJavaType(provider).toJavaName());
            }
            printer.dedent();
        }
    }

    private static void registerSunMSCAPIConfig(BeforeAnalysisAccess a) {
        JNIRegistrationSupport.singleton().registerJNILibrary("sunmscapi");

        registerForThrowNew(a, "java.security.cert.CertificateParsingException", "java.security.InvalidKeyException",
                        "java.security.KeyException", "java.security.KeyStoreException", "java.security.ProviderException",
                        "java.security.SignatureException", "java.lang.OutOfMemoryError");

        if (isMscapiModulePresent) {
            /*
             * JDK-6782021 changed the `loadKeysOrCertificateChains` method signature, so we try the
             * new signature first and fall back to the old one in case we're on a JDK without the
             * change.
             */
            a.registerReachabilityHandler(SecurityServicesFeature::registerLoadKeysOrCertificateChains,
                            optionalMethod(a, "sun.security.mscapi.CKeyStore", "loadKeysOrCertificateChains", String.class, int.class).orElseGet(() -> method(a, "sun.security.mscapi.CKeyStore",
                                            "loadKeysOrCertificateChains", String.class)));
            a.registerReachabilityHandler(SecurityServicesFeature::registerGenerateCKeyPair,
                            method(a, "sun.security.mscapi.CKeyPairGenerator$RSA", "generateCKeyPair", String.class, int.class, String.class));
            a.registerReachabilityHandler(SecurityServicesFeature::registerCPrivateKeyOf,
                            method(a, "sun.security.mscapi.CKeyStore", "storePrivateKey", String.class, byte[].class, String.class, int.class));
            a.registerReachabilityHandler(SecurityServicesFeature::registerCPublicKeyOf,
                            method(a, "sun.security.mscapi.CSignature", "importECPublicKey", String.class, byte[].class, int.class),
                            method(a, "sun.security.mscapi.CSignature", "importPublicKey", String.class, byte[].class, int.class));
        }
    }

    private static void registerSunMSCAPILibraryDependencies(String library) {
        if (library.equals("sunmscapi")) {
            NativeLibraries nativeLibraries = NativeLibraries.singleton();
            /* Library sunmscapi depends on ncrypt and crypt32. */
            nativeLibraries.addDynamicLibrary("ncrypt");
            nativeLibraries.addDynamicLibrary("crypt32");
        }
    }

    private static void registerLoadKeysOrCertificateChains(DuringAnalysisAccess a) {
        JVMCIRuntimeJNIAccess.register(constructor(a, "java.util.ArrayList"));
        JVMCIRuntimeJNIAccess.register(method(a, "sun.security.mscapi.CKeyStore", "generateCertificate", byte[].class, Collection.class));
        JVMCIRuntimeJNIAccess.register(method(a, "sun.security.mscapi.CKeyStore", "generateCertificateChain", String.class, Collection.class));
        JVMCIRuntimeJNIAccess.register(method(a, "sun.security.mscapi.CKeyStore", "generateKeyAndCertificateChain", boolean.class, String.class, long.class, long.class, int.class, Collection.class));
    }

    private static void registerGenerateCKeyPair(DuringAnalysisAccess a) {
        JVMCIRuntimeJNIAccess.register(constructor(a, "sun.security.mscapi.CKeyPair", String.class, long.class, long.class, int.class));
    }

    private static void registerCPrivateKeyOf(DuringAnalysisAccess a) {
        JVMCIRuntimeJNIAccess.register(method(a, "sun.security.mscapi.CPrivateKey", "of", String.class, long.class, long.class, int.class));
    }

    private static void registerCPublicKeyOf(DuringAnalysisAccess a) {
        JVMCIRuntimeJNIAccess.register(method(a, "sun.security.mscapi.CPublicKey", "of", String.class, long.class, long.class, int.class));
    }

    private static void linkJaas(DuringAnalysisAccess a) {
        JVMCIRuntimeJNIAccess.register(fields(a, "com.sun.security.auth.module.UnixSystem", "username", "uid", "gid", "groups"));
    }

    private Iterable<ResolvedJavaType> computeKnownServices() {
        EconomicSet<ResolvedJavaType> allKnownServices = EconomicSet.create();
        for (Class<?> service : knownServices) {
            allKnownServices.add(GuestAccess.get().lookupType(service));
        }
        if (JVMCIReflectionUtil.bootModuleLayer().findModule("java.security.sasl").isPresent()) {
            allKnownServices.add(loader.guestTypes.findType("javax.security.sasl.SaslClientFactory").getOrFail());
            allKnownServices.add(loader.guestTypes.findType("javax.security.sasl.SaslServerFactory").getOrFail());
        }
        if (JVMCIReflectionUtil.bootModuleLayer().findModule("java.xml.crypto").isPresent()) {
            allKnownServices.add(loader.guestTypes.findType("javax.xml.crypto.dsig.TransformService").getOrFail());
            allKnownServices.add(loader.guestTypes.findType("javax.xml.crypto.dsig.XMLSignatureFactory").getOrFail());
            allKnownServices.add(loader.guestTypes.findType("javax.xml.crypto.dsig.keyinfo.KeyInfoFactory").getOrFail());
        }
        if (JVMCIReflectionUtil.bootModuleLayer().findModule("java.smartcardio").isPresent()) {
            allKnownServices.add(loader.guestTypes.findType("javax.smartcardio.TerminalFactory").getOrFail());
        }
        for (String value : Options.AdditionalSecurityServiceTypes.getValue().values()) {
            for (String serviceClazzName : value.split(",")) {
                ResolvedJavaType serviceClazz = loader.guestTypes.findType(serviceClazzName).get();
                UserError.guarantee(serviceClazz != null, "Unable to find additional security service class %s", serviceClazzName);
                allKnownServices.add(serviceClazz);
            }
        }
        return allKnownServices;
    }

    private ResolvedJavaType classSaslClient;
    private ResolvedJavaType classSaslServer;

    private void registerSASLReachabilityHandlers(BeforeAnalysisAccess access) {
        /*
         * Sasl does not conform to the JCA - the service has no getInstance method. We instead use
         * the Sasl facade class for our reachability handlers.
         */
        String saslRegistrationFailureMessage = "Failed to enable automatic SASL provider registration: %s";
        String saslClassName = "javax.security.sasl.Sasl";
        try {
            TypeResult<ResolvedJavaType> saslClassLookup = loader.guestTypes.findType(saslClassName);
            if (!saslClassLookup.isPresent()) {
                trace(saslRegistrationFailureMessage, saslClassName);
                return;
            }

            ResolvedJavaType saslClass = saslClassLookup.getOrFail();

            classSaslClient = loader.guestTypes.typeForName("javax.security.sasl.SaslClient");
            classSaslServer = loader.guestTypes.typeForName("javax.security.sasl.SaslServer");

            GuestAccess guest = GuestAccess.get();
            ResolvedJavaMethod createSaslClient = guest.lookupMethod(saslClass, "createSaslClient", String[].class, String.class, String.class, String.class, Map.class, CallbackHandler.class);
            access.registerReachabilityHandler(a -> registerServices(a, createSaslClient, classSaslClient), createSaslClient);
            ResolvedJavaMethod createSaslServer = guest.lookupMethod(saslClass, "createSaslServer", String.class, String.class, String.class, Map.class, CallbackHandler.class);
            access.registerReachabilityHandler(a -> registerServices(a, createSaslServer, classSaslServer), createSaslServer);
        } catch (ClassNotFoundException | NoSuchMethodError e) {
            trace(saslRegistrationFailureMessage, e);
        }
    }

    private void registerServiceReachabilityHandlers(BeforeAnalysisAccessImpl access) {
        GuestAccess guest = GuestAccess.get();
        getSpiClassMethod = guest.lookupMethod(guest.lookupType(Security.class), "getSpiClass", String.class);
        availableServices = computeAvailableServices(guest);
        constructorParameterClasses = constructorParameterClasses(guest);

        /*
         * The JCA defines the list of standard service classes available in the JDK. Each service
         * class implements a series of getInstance() factory methods which return concrete service
         * implementations, retrieved from the installed Provider objects. When a specific algorithm
         * type is requested at run time, by calling one of the getInstance() methods, the JCA finds
         * the corresponding implementation class by searching each provider's database and uses
         * reflection to instantiate the concrete service class. This API is the recommended
         * mechanism for requesting cryptographic services.
         *
         * The logic below registers reachability handlers for getInstance() methods of all service
         * classes. When one of the getInstance() methods becomes reachable all concrete
         * implementation classes corresponding to that service type are registered for reflection.
         *
         * See: https://docs.oracle.com/en/java/javase/11/security/index.html for more details.
         */

        for (ResolvedJavaType serviceClass : computeKnownServices()) {
            BiConsumer<JVMCIFeatureAccess.DuringAnalysisAccess, ResolvedJavaMethod> handler = (a, t) -> registerServices((DuringAnalysisAccessImpl) a, t, serviceClass);
            /* Class.getMethods also includes inherited public factory methods. */
            JavaConstant mirror = guest.getProviders().getConstantReflection().asJavaClass(serviceClass);
            for (ResolvedJavaMethod method : guest.asResolvedJavaMethods(guest.invoke(GuestAccess.elements().java_lang_Class_getMethods, mirror))) {
                if (method.getName().equals("getInstance")) {
                    checkGetInstanceMethod(method);
                    /* The handler will be executed only once if any of the methods is triggered. */
                    access.registerMethodOverrideReachabilityHandler(handler, method);
                }
            }
        }

        if (JVMCIReflectionUtil.bootModuleLayer().findModule("java.security.sasl").isPresent()) {
            registerSASLReachabilityHandlers(access);
        }

        /*
         * On Oracle JDK the SecureRandom service implementations are not automatically discovered
         * by the mechanism above because SecureRandom.getInstance() is not invoked. For example
         * java.security.SecureRandom.getDefaultPRNG() calls
         * java.security.Provider.Service.newInstance() directly. On Open JDK
         * SecureRandom.getInstance() is used instead.
         */
        Optional<ResolvedJavaMethod> defaultSecureRandomService = optionalMethod(access, "java.security.Provider", "getDefaultSecureRandomService");
        defaultSecureRandomService.ifPresent(m -> access.registerMethodOverrideReachabilityHandler((a, t) -> registerServices((DuringAnalysisAccessImpl) a, t, SECURE_RANDOM_SERVICE), m));
    }

    private void registerServices(DuringAnalysisAccess access, ResolvedJavaMethod trigger, ResolvedJavaType serviceClass) {
        /*
         * SPI classes, i.e., base classes for concrete service implementations, such as
         * java.security.MessageDigestSpi, can be dynamically loaded to double-check the base type
         * of newly allocated SPI object. This only applies to SPIs in the java.security package,
         * but not any of its sub-packages. See java.security.Security.getSpiClass().
         */
        String serviceType = getServiceType(serviceClass);

        if (JVMCIReflectionUtil.getPackageName(serviceClass).equals("java.security")) {
            registerSpiClass(getSpiClassMethod, serviceType);
        }
        registerServices(access, trigger, serviceType);
    }

    private String getServiceType(ResolvedJavaType serviceClass) {
        Objects.requireNonNull(serviceClass);
        // Checkstyle: allow Class.getSimpleName
        String simpleName = JVMCIReflectionUtil.getSimpleName(serviceClass);
        // Checkstyle: disallow Class.getSimpleName
        return serviceClass.equals(classSaslClient) || serviceClass.equals(classSaslServer) ? simpleName + "Factory" : simpleName;
    }

    ConcurrentHashMap<String, Boolean> processedServiceClasses = new ConcurrentHashMap<>();

    private void registerServices(DuringAnalysisAccess access, ResolvedJavaMethod trigger, String serviceType) {
        /*
         * registerMethodOverrideReachabilityHandler() invokes the callback "once during analysis
         * for each time a method that overrides the specified param baseMethod is determined to be
         * reachable at run time", therefore we need to make sure that each serviceClass is
         * processed only once.
         */
        processedServiceClasses.computeIfAbsent(serviceType, _ -> {
            doRegisterServices(access, trigger, serviceType);
            return true;
        });
    }

    private void doRegisterServices(DuringAnalysisAccess access, ResolvedJavaMethod trigger, String serviceType) {
        try (TracingAutoCloseable _ = trace(access, trigger, serviceType)) {
            for (GuestService service : availableServices.getOrDefault(serviceType, List.of())) {
                registerService(access, service);
            }
            if (serviceType.equals(KEM_SERVICE)) {
                registerHybridProviderServices(access);
            }
        }
    }

    private void registerHybridProviderServices(DuringAnalysisAccess access) {
        String name = "sun.security.ssl.HybridProvider";
        optionalType(access, name).ifPresent(hybridProviderType -> {
            ResolvedJavaType originalType = OriginalClassProvider.getOriginalType(hybridProviderType);
            // Constant reflection does not initialize the class before reading static fields.
            originalType.initialize();
            JavaConstant providerConst = JVMCIReflectionUtil.readStaticField(originalType, "PROVIDER");
            // This provider is outside Security.getProviders(). Retain the exact guest instance.
            for (GuestService service : servicesOf(GuestAccess.get(), providerConst)) {
                registerService(access, service);
            }
            registerProvider(access, providerConst);
        });
    }

    /** Service.getInstance() methods must be public static and should return the service type. */
    private static void checkGetInstanceMethod(ResolvedJavaMethod method) {
        VMError.guarantee(method.isPublic());
        VMError.guarantee(method.isStatic());
        VMError.guarantee(method.getDeclaringClass().equals(method.getSignature().getReturnType(method.getDeclaringClass())));
    }

    private static JavaConstant installedProviders(GuestAccess guest) {
        return guest.invokeStatic(guest.lookupMethod(guest.lookupType(Security.class), "getProviders"));
    }

    /**
     * Collect available services, organized by service type. JDK doesn't have a way to iterate
     * services by type so we need to build our own structure.
     */
    private static Map<String, List<GuestService>> computeAvailableServices(GuestAccess guest) {
        Map<String, List<GuestService>> services = new HashMap<>();
        GuestCollectionHelper.forEachArrayElement(installedProviders(guest), provider -> {
            // Request the stable hash in the provider's VM before JCE populates its identity cache.
            if (!ImageLayerBuildingSupport.buildingImageLayer()) {
                String className = guest.getProviders().getMetaAccess().lookupJavaType(provider).toClassName();
                int hash = IdentityHashCodeSupport.identityHashCodeFromValueHash(className.hashCode());
                guest.getProviders().getConstantReflection().makeIdentityHashCode(provider, hash);
            }
            for (GuestService service : servicesOf(guest, provider)) {
                services.computeIfAbsent(service.type(), _ -> new ArrayList<>()).add(service);
            }
        });
        return services;
    }

    private static List<GuestService> servicesOf(GuestAccess guest, JavaConstant provider) {
        ResolvedJavaType providerType = guest.lookupType(Provider.class);
        String providerName = guest.asHostString(guest.invoke(guest.lookupMethod(providerType, "getName"), provider));
        JavaConstant services = guest.invoke(guest.lookupMethod(providerType, "getServices"), provider);
        ResolvedJavaType serviceType = guest.lookupType(Service.class);
        var getType = guest.lookupMethod(serviceType, "getType");
        var getAlgorithm = guest.lookupMethod(serviceType, "getAlgorithm");
        var getClassName = guest.lookupMethod(serviceType, "getClassName");
        var getAttribute = guest.lookupMethod(serviceType, "getAttribute", String.class);
        List<GuestService> result = new ArrayList<>();
        GuestCollectionHelper.forEachCollectionElement(services, service -> {
            String type = guest.asHostString(guest.invoke(getType, service));
            String algorithm = guest.asHostString(guest.invoke(getAlgorithm, service));
            String className = guest.asHostString(guest.invoke(getClassName, service));
            // Ignore incomplete descriptors as in Provider.Service.isValid() (GR-40544).
            if (type != null && algorithm != null && className != null) {
                String keyClasses = supportsKeyClasses(type) ? guest.asHostString(guest.invoke(getAttribute, service, guest.asGuestString("SupportedKeyClasses"))) : null;
                result.add(new GuestService(provider, providerName, type, algorithm, className, keyClasses));
            }
        });
        return result;
    }

    /** Only engines known to this JDK have a predetermined constructor parameter type. */
    private static Map<String, ResolvedJavaType> constructorParameterClasses(GuestAccess guest) {
        ResolvedJavaType provider = guest.lookupType(Provider.class);
        provider.initialize();
        JavaConstant engines = JVMCIReflectionUtil.readStaticField(provider, "knownEngines");
        ResolvedJavaType description = guest.lookupType("java.security.Provider$EngineDescription");
        Map<String, ResolvedJavaType> parameters = new HashMap<>();
        GuestCollectionHelper.forEachMapEntry(engines, (name, engine) -> {
            JavaConstant parameter = JVMCIReflectionUtil.readInstanceField(engine, description, "constructorParameterClass");
            if (!parameter.isNull()) {
                parameters.put(guest.asHostString(name), guest.getProviders().getConstantReflection().asJavaType(parameter));
            }
        });
        return parameters;
    }

    private static void registerSpiClass(ResolvedJavaMethod getSpiClassMethod, String serviceType) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant spiClass = guest.invokeStatic(getSpiClassMethod, guest.asGuestString(serviceType));
        // The constructor is not needed for the SPI type check.
        JVMCIRuntimeReflection.register(guest.getProviders().getConstantReflection().asJavaType(spiClass));
    }

    private void installGuestProviderConfiguration(GuestAccess guest, JavaConstant properties) {
        ResolvedJavaType config = guest.lookupType(RuntimeSecurityProviderConfiguration.class);
        var configConstructor = JVMCIReflectionUtil.getDeclaredConstructor(config, guest.lookupType(Properties.class));
        JavaConstant configuration = guest.invoke(configConstructor, null, properties);
        GuestImageSingletonSupport.add(config, configuration);

        // The runtime queries this layer's requested providers and verification outcomes. Keep
        // the builder's service discovery and layer validation state in the builder.
        String[] requested = Options.AdditionalSecurityProviders.getValue().values().toArray(String[]::new);
        JavaConstant providers = guest.invokeStatic(guest.lookupMethod(guest.lookupType(List.class), "of", Object[].class), guest.asGuestStringArray(requested));
        var type = guest.lookupType(LayeredSecurityProvidersSupport.class);
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), type, List.class, Properties.class);
        guestProviderRegistrations = guest.invoke(constructor, null, providers, properties);
        GuestImageSingletonSupport.add(type, guestProviderRegistrations);
    }

    private void registerProvider(DuringAnalysisAccess access, JavaConstant provider) {
        if (!usedProviders.add(provider)) {
            return;
        }
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType providerType = guest.lookupType(Provider.class);
        ResolvedJavaType implementation = guest.getProviders().getMetaAccess().lookupJavaType(provider);
        registerForReflection(implementation);
        // Initialize the lazy entries and run the guest JDK's own provider verification. The
        // verification cache keys refer to provider identities, not provider names or classes.
        guest.invoke(guest.lookupMethod(providerType, "entrySet"), provider);
        var verify = guest.lookupMethod(guest.lookupType("javax.crypto.JceSecurity"), "getVerificationResult", Provider.class);
        JavaConstant result = guest.invokeStatic(verify, provider);
        if (printer.enabled()) {
            trace("JCE verification of %s %s", implementation.toClassName(), result.isNull() ? "succeeded" : "failed");
        }
        if (providerCache != null) {
            providerCache.registerUsed(provider);
            return;
        }

        String name = guest.asHostString(guest.invoke(guest.lookupMethod(providerType, "getName"), provider));
        LayeredSecurityProvidersSupport support = LayeredSecurityProvidersSupport.currentLayer();
        Object verificationResult = Boolean.TRUE;
        if (!result.isNull()) {
            VMError.guarantee(guest.lookupType(Exception.class).isInstance(result), "Unexpected verification result for %s", name);
            if (guest.isFullyIsolated()) {
                JavaConstant message = guest.invoke(guest.lookupMethod(guest.lookupType(Throwable.class), "toString"), result);
                verificationResult = new SecurityException(guest.asHostString(message));
            } else {
                verificationResult = guest.asHostObject(Exception.class, result);
            }
        }
        support.addVerifiedSecurityProvider(name, verificationResult);
        if (guestProviderRegistrations != null) {
            // A null verification result denotes success. Preserve any failure in the guest.
            JavaConstant outcome = result.isNull() ? JVMCIReflectionUtil.readStaticField(guest.lookupType(Boolean.class), "TRUE") : result;
            var add = guest.lookupMethod(guest.lookupType(LayeredSecurityProvidersSupport.class), "addVerifiedSecurityProvider", String.class, Object.class);
            guest.invoke(add, guestProviderRegistrations, guest.asGuestString(name), outcome);
        }

        // Providers missed by automatic discovery still need reflection and a service descriptor.
        String providerFQName = implementation.toClassName();
        if (support.isSecurityProviderNotLoaded(providerFQName)) {
            Set<String> registeredProviders = new HashSet<>(); // noEconomicSet(unimplemented)
            ServiceLoaderFeature.registerProviderForRuntimeReflectionAccess(access, providerFQName, registeredProviders);
            ServiceLoaderFeature.registerProviderForRuntimeResourceAccess(access.getApplicationClassLoader().getUnnamedModule(), Provider.class.getName(), registeredProviders);
        }
    }

    private void registerService(DuringAnalysisAccess a, GuestService service) {
        TypeResult<ResolvedJavaType> serviceClassResult = loader.guestTypes.findType(service.className());
        if (serviceClassResult.isPresent()) {
            try (TracingAutoCloseable _ = trace(service)) {
                registerForReflection(serviceClassResult.get());

                ResolvedJavaType ctrParamClass = constructorParameterClasses.get(service.type());
                if (ctrParamClass != null) {
                    registerForReflection(ctrParamClass);
                    trace("Registered service constructor parameter class: %s", ctrParamClass.toClassName());
                }

                if (supportsKeyClasses(service.type())) {
                    for (String keyClassName : getSupportedKeyClasses(service)) {
                        loader.guestTypes.findType(keyClassName).ifPresent(SecurityServicesFeature::registerForReflection);
                    }
                }
                if (service.type().equals(KEY_STORE) && service.algorithm().equals(JKS)) {
                    registerJks(loader);
                }
                if (service.type().equals(CERTIFICATE_FACTORY) && service.algorithm().equals(X509)) {
                    registerX509Extensions(a);
                }
                registerProvider(a, service.provider());
            }
        } else {
            trace("Cannot register service %s. Reason: %s.", asString(service), serviceClassResult.getException());
        }
    }

    /**
     * Register the default JavaKeyStore, JKS, for reflection. It is not registered as a key store
     * implementation in any provider, but it is registered as a primary key store for
     * JavaKeyStore$DualFormatJKS, i.e., the KeyStore.JKS implementation class in the SUN provider,
     * and dynamically allocated by sun.security.provider.KeyStoreDelegator.engineLoad().
     */
    private void registerJks(ImageClassLoader loader) {
        ResolvedJavaType javaKeyStoreJks = loader.guestTypes.findType("sun.security.provider.JavaKeyStore$JKS").getOrFail();
        registerForReflection(javaKeyStoreJks);
        trace("Registered KeyStore.JKS implementation class: %s", javaKeyStoreJks.toClassName());
    }

    /**
     * Register the x509 certificate extension classes for reflection.
     */
    private void registerX509Extensions(DuringAnalysisAccess a) {
        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
        /*
         * The OIDInfo class which represents the values in the map is not visible. Get the list of
         * extension names through reflection, i.e., the keys in the map, and use the
         * OIDMap.getClass(name) API to get the extension classes.
         */
        GuestAccess guest = GuestAccess.get();
        ResolvedJavaType oidMap = guest.lookupType(OIDMap.class);
        oidMap.initialize();
        ResolvedJavaMethod getClass = guest.lookupMethod(oidMap, "getClass", String.class);
        GuestCollectionHelper.forEachMapEntry(JVMCIReflectionUtil.readStaticField(oidMap, "nameMap"), (name, _) -> {
            JavaConstant mirror = guest.invokeStatic(getClass, name);
            ResolvedJavaType extensionClass = guest.getProviders().getConstantReflection().asJavaType(mirror);
            assert guest.lookupType(sun.security.x509.Extension.class).isAssignableFrom(extensionClass);
            registerForReflection(extensionClass);
            trace("Registered X.509 extension class: %s", extensionClass.toClassName());
        });
        access.rescanRoot(oidMapField, scanReason);
    }

    @Override
    public void duringAnalysis(DuringAnalysisAccess a) {
        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
        access.rescanRoot(oidTableField, scanReason);
        if (providerCache != null) {
            providerCache.rescan(access, scanReason);
        }
    }

    @Override
    public void cleanup() {
        printer.endTracing();
    }

    private static void registerForReflection(ResolvedJavaType type) {
        JVMCIRuntimeReflection.register(type);
        JVMCIRuntimeReflection.register(GuestClassQueries.constructors(type, false));
    }

    private static boolean supportsKeyClasses(String type) {
        return type.equals(SIGNATURE_SERVICE) || type.equals(CIPHER_SERVICE) || type.equals(KEY_AGREEMENT_SERVICE);
    }

    private static String[] getSupportedKeyClasses(GuestService service) {
        assert supportsKeyClasses(service.type());
        String supportedKeyClasses = service.supportedKeyClasses();
        if (supportedKeyClasses != null) {
            return supportedKeyClasses.split("\\|");
        }
        return emptyStringArray;
    }

    private void trace(String format, Object... args) {
        printer.trace((indent) -> indent + String.format(format + "%n", args));
    }

    abstract static class TracingAutoCloseable implements AutoCloseable {
        /** Without declaring close() javac complains that the try-with-resource needs a catch. */
        @Override
        public abstract void close();
    }

    private TracingAutoCloseable trace(GuestService service) {
        return new TracingAutoCloseable() {
            {
                printer.trace((indent) -> String.format("%s%s%n", indent, asString(service)));
                printer.indent();
            }

            @Override
            public void close() {
                printer.dedent();
            }
        };
    }

    private TracingAutoCloseable trace(DuringAnalysisAccess a, ResolvedJavaMethod trigger, String serviceType) {
        return new TracingAutoCloseable() {
            {
                printer.indent();
                printer.trace((indent) -> {
                    DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
                    AnalysisMethod analysisMethod = access.asAnalysisMethod(trigger);
                    String msg = String.format("Service factory method %s is reachable.%n", analysisMethod.asStackTraceElement(0));
                    msg += String.format("%sAnalysis parsing context: %s", indent, ReportUtils.parsingContext(analysisMethod, indent + "    "));
                    msg += String.format("%sReachability of %s service type API triggers registration of following services:%n", indent, serviceType);
                    return msg;
                });
                printer.indent();
            }

            @Override
            public void close() {
                printer.dedent();
                printer.dedent();
                trace("");
            }
        };
    }

    private static String asString(GuestService s) {
        String str = "";
        str += "Type: " + s.type() + ", ";
        str += "Provider: " + s.providerName() + ", ";
        str += "Algorithm: " + s.algorithm() + ", ";
        str += "Class: " + s.className();
        if (supportsKeyClasses(s.type())) {
            str += ", " + "SupportedKeyClasses: " + Arrays.toString(getSupportedKeyClasses(s));
        }
        return str;
    }

    private static final class SecurityServicesPrinter {
        private static final int INDENT = 4;
        private PrintWriter writer;
        // Reachability callbacks on different analysis workers can overlap.
        private final ThreadLocal<Integer> indentation = ThreadLocal.withInitial(() -> 0);

        boolean enabled() {
            return writer != null;
        }

        void startTracing() {
            File reportFile = reportFile(SubstrateOptions.reportsPath());
            System.out.println("# Printing security services automatic registration to: " + reportFile);
            try {
                writer = new PrintWriter(new FileWriter(reportFile));
            } catch (IOException e) {
                throw VMError.shouldNotReachHere(e);
            }
        }

        void trace(Function<String, String> strFunction) {
            if (enabled()) {
                writer.print(strFunction.apply(" ".repeat(indentation.get())));
            }
        }

        void indent() {
            if (enabled()) {
                indentation.set(indentation.get() + INDENT);
            }
        }

        void dedent() {
            if (enabled()) {
                indentation.set(indentation.get() - INDENT);
            }
        }

        void endTracing() {
            if (enabled()) {
                writer.close();
                writer = null;
            }
        }

        private static File reportFile(String reportsPath) {
            return ReportUtils.reportFile(reportsPath, "security_services", "txt");
        }
    }
}
