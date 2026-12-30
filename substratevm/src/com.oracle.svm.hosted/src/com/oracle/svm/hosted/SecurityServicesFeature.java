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
import static com.oracle.svm.hosted.SecurityServicesFeature.SecurityServicesPrinter.dedent;
import static com.oracle.svm.hosted.SecurityServicesFeature.SecurityServicesPrinter.indent;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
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
import org.graalvm.nativeimage.hosted.RuntimeReflection;

import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.reports.ReportUtils;
import com.oracle.svm.core.FutureDefaultsOptions;
import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.OS;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.feature.JVMCIFeatureAccess;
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
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.option.AccumulatingLocatableMultiOptionValue;
import com.oracle.svm.shared.option.HostedOptionKey;
import com.oracle.svm.shared.util.ModuleSupport;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.JVMCIRuntimeClassInitializationSupport;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.TypeResult;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeJNIAccess;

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
    /** Given a service type will return its constructor parameters, if any. */
    private Function<String, Class<?>> ctrParamClassAccessor;
    /** Access Security.getSpiClass. */
    private Method getSpiClassMethod;
    /** All available services, organized by service type. */
    private Map<String, EconomicSet<Service>> availableServices;

    /** All providers deemed to be used by this feature. */
    private final Set<Provider> usedProviders = ConcurrentHashMap.newKeySet();

    /** Providers marked as used by the user. */
    private final EconomicSet<String> manuallyMarkedUsedProviderClassNames = EconomicSet.create();

    private SecurityProviderCache providerCache;
    private JavaConstant guestProviderRegistrations;
    private ResolvedJavaField oidTableField;
    private ResolvedJavaField oidMapField;

    private Class<?> jceSecurityClass;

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
        DuringSetupAccessImpl access = (DuringSetupAccessImpl) a;
        JVMCIRuntimeClassInitializationSupport rci = JVMCIRuntimeClassInitializationSupport.singleton();
        GuestAccess guest = GuestAccess.get();
        oidTableField = JVMCIReflectionUtil.getUniqueDeclaredField(access.getImageClassLoader().guestTypes.findType("sun.security.util.ObjectIdentifier").getOrFail(), "oidTable");
        oidMapField = JVMCIReflectionUtil.getUniqueDeclaredField(guest.lookupType(OIDMap.class), "oidMap");
        if (!FutureDefaultsOptions.securityProvidersInitializedAtRunTime()) {
            addManuallyConfiguredUsedProviders(access);
        } else {
            Properties securityProperties = SharedSecrets.getJavaSecurityPropertiesAccess().getInitialProperties();
            ImageSingletons.add(LayeredSecurityProvidersSupport.class, new LayeredSecurityProvidersSupport(Options.AdditionalSecurityProviders.getValue().values(), securityProperties));
            if (ImageLayerBuildingSupport.lastImageBuild()) {
                if (guest.isFullyIsolated()) {
                    installGuestProviderConfiguration(guest, securityProperties);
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
        jceSecurityClass = loader.findClassOrFail("javax.crypto.JceSecurity");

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

        if (!FutureDefaultsOptions.securityProvidersInitializedAtRunTime()) {
            var substitutions = ((Inflation) access.getBigBang()).getAnnotationSubstitutionProcessor();
            providerCache = new SecurityProviderCache(access, type -> !substitutions.isDeleted(type) && manuallyMarkedUsedProviderClassNames.contains(type.toJavaName()),
                            Options.TraceSecurityServices.getValue() ? SecurityServicesFeature::traceRemovedProviders : null);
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

    private static void traceRemovedProviders(List<JavaConstant> removedProviders) {
        if (removedProviders == null || removedProviders.isEmpty()) {
            trace("No security providers have been removed.");
        } else {
            trace("The following security providers were deemed to be unused and removed:");
            SecurityServicesPrinter.indent();
            trace("ProviderName - ProviderClass");
            GuestAccess guest = GuestAccess.get();
            var getName = guest.lookupMethod(guest.lookupType(Provider.class), "getName");
            for (JavaConstant provider : removedProviders) {
                trace("%s - %s", guest.asHostString(guest.invoke(getName, provider)), guest.getProviders().getMetaAccess().lookupJavaType(provider).toJavaName());
            }
            SecurityServicesPrinter.dedent();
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
        ctrParamClassAccessor = getConstructorParameterClassAccessor(loader);
        getSpiClassMethod = getSpiClassMethod();
        availableServices = computeAvailableServices();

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

        GuestAccess guest = GuestAccess.get();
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
            EconomicSet<Service> services = availableServices.get(serviceType);
            VMError.guarantee(services != null);
            for (Service service : services) {
                registerService(access, service, null);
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
            /*
             * Service metadata and verification use the builder's JDK providers. This provider
             * lives in a JDK field outside Security.getProviders(), so the guest cache needs the
             * exact instance from that field rather than a lookup by provider name.
             */
            GuestAccess guest = GuestAccess.get();
            Provider provider;
            if (guest.isFullyIsolated()) {
                provider = ReflectionUtil.readStaticField(ReflectionUtil.lookupClass(name), "PROVIDER");
                var getName = guest.lookupMethod(guest.lookupType(Provider.class), "getName");
                ResolvedJavaType providerType = guest.getProviders().getMetaAccess().lookupJavaType(providerConst);
                VMError.guarantee(guest.lookupType(provider.getClass()).equals(providerType) && provider.getName().equals(guest.asHostString(guest.invoke(getName, providerConst))),
                                "Guest provider differs from the selected provider %s", provider.getName());
            } else {
                provider = guest.getSnippetReflection().asObject(Provider.class, providerConst);
            }
            for (Service service : provider.getServices()) {
                registerService(access, service, providerConst);
            }
            registerProvider(access, provider, providerConst);
        });
    }

    /** Service.getInstance() methods must be public static and should return the service type. */
    private static void checkGetInstanceMethod(ResolvedJavaMethod method) {
        VMError.guarantee(method.isPublic());
        VMError.guarantee(method.isStatic());
        VMError.guarantee(method.getDeclaringClass().equals(method.getSignature().getReturnType(method.getDeclaringClass())));
    }

    /**
     * Collect available services, organized by service type. JDK doesn't have a way to iterate
     * services by type so we need to build our own structure.
     */
    private static Map<String, EconomicSet<Service>> computeAvailableServices() {
        Map<String, EconomicSet<Service>> availableServices = new HashMap<>();
        for (Provider provider : Security.getProviders()) {
            for (Service s : provider.getServices()) {
                if (isValid(s)) {
                    availableServices.computeIfAbsent(s.getType(), _ -> EconomicSet.create()).add(s);
                }
            }
        }
        return availableServices;
    }

    /**
     * Check is service is valid. See {@code java.security.Provider.Service#isValid()}.
     *
     * Presumably, this is only needed due to an upstream bug introduced in JDK 19 [GR-40544].
     */
    private static boolean isValid(Service s) {
        return (s.getType() != null) && (s.getAlgorithm() != null) && (s.getClassName() != null);
    }

    /**
     * Return a Function which given the serviceType as a String will return the corresponding
     * constructor parameter Class, or null.
     */
    private static Function<String, Class<?>> getConstructorParameterClassAccessor(ImageClassLoader loader) {
        Map<String, /* EngineDescription */ Object> knownEngines = ReflectionUtil.readStaticField(Provider.class, "knownEngines");
        Class<?> clazz = loader.findClassOrFail("java.security.Provider$EngineDescription");
        Field consParamClassField = ReflectionUtil.lookupField(clazz, "constructorParameterClass");

        /*
         * The returned lambda captures the value of the Provider.knownEngines map retrieved above,
         * and it uses it to find the parameterClass corresponding to the serviceType parameter.
         */
        return (serviceType) -> {
            try {
                /*
                 * Access the Provider.knownEngines map and extract the EngineDescription
                 * corresponding to the serviceType. Note that the map holds EngineDescription(s) of
                 * only those service types that are shipped in the JDK. From the EngineDescription
                 * object extract the value of the constructorParameterClassName field then, if the
                 * class name is not null, get the corresponding Class<?> object and return it.
                 */
                /* EngineDescription */
                Object engineDescription = knownEngines.get(serviceType);
                /*
                 * This isn't an engine known to the Provider (which actually means that it isn't
                 * one that's shipped in the JDK), so we don't have the predetermined knowledge of
                 * the constructor param class.
                 */
                if (engineDescription == null) {
                    return null;
                }
                return (Class<?>) consParamClassField.get(engineDescription);
            } catch (IllegalAccessException e) {
                VMError.shouldNotReachHere(e);
            }
            return null;
        };
    }

    private static Method getSpiClassMethod() {
        try {
            Method method = Security.class.getDeclaredMethod("getSpiClass", String.class);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException ex) {
            throw VMError.shouldNotReachHere(ex);
        }
    }

    /**
     * Given a service class, e.g., MessageDigest, returns the corresponding SPI class, e.g.,
     * MessageDigestSpi. Only available for SPIs in the java.security package, but not any of its
     * sub-packages.
     */
    private static void registerSpiClass(Method getSpiClassMethod, String serviceType) {
        try {
            Class<?> spiClass = (Class<?>) getSpiClassMethod.invoke(null, serviceType);
            /* The constructor doesn't need to be registered, objects are not allocated. */
            RuntimeReflection.register(spiClass);
        } catch (IllegalAccessException | InvocationTargetException ex) {
            throw VMError.shouldNotReachHere(ex);
        }
    }

    private void installGuestProviderConfiguration(GuestAccess guest, Properties securityProperties) {
        String[] keys = securityProperties.stringPropertyNames().toArray(String[]::new);
        String[] values = Arrays.stream(keys).map(securityProperties::getProperty).toArray(String[]::new);
        ResolvedJavaType config = guest.lookupType(RuntimeSecurityProviderConfiguration.class);
        ResolvedJavaMethod create = guest.lookupMethod(config, "create", String[].class, String[].class);
        JavaConstant configuration = guest.invokeStatic(create, guest.asGuestStringArray(keys), guest.asGuestStringArray(values));
        GuestImageSingletonSupport.add(config, configuration);

        // The runtime queries this layer's requested providers and verification outcomes. Keep
        // the builder's service discovery and layer validation state in the builder.
        String[] requested = Options.AdditionalSecurityProviders.getValue().values().toArray(String[]::new);
        JavaConstant providers = guest.invokeStatic(guest.lookupMethod(guest.lookupType(List.class), "of", Object[].class), guest.asGuestStringArray(requested));
        JavaConstant properties = guest.invoke(guest.lookupMethod(config, "getSavedInitialSecurityProperties"), configuration);
        var type = guest.lookupType(LayeredSecurityProvidersSupport.class);
        var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), type, List.class, Properties.class);
        guestProviderRegistrations = guest.invoke(constructor, null, providers, properties);
        GuestImageSingletonSupport.add(type, guestProviderRegistrations);
    }

    private void recordGuestProviderVerification(String name, Object verificationResult) {
        GuestAccess guest = GuestAccess.get();
        JavaConstant result;
        if (verificationResult == Boolean.TRUE) {
            result = JVMCIReflectionUtil.readStaticField(guest.lookupType(Boolean.class), "TRUE");
        } else {
            // Preserve the rejection without retaining the builder's exception or its provider.
            VMError.guarantee(verificationResult instanceof Exception, "Unexpected verification result for %s", name);
            var constructor = JVMCIReflectionUtil.getDeclaredConstructor(guest.getProviders().getMetaAccess(), guest.lookupType(SecurityException.class), String.class);
            result = guest.invoke(constructor, null, guest.asGuestString(verificationResult.toString()));
        }
        var add = guest.lookupMethod(guest.lookupType(LayeredSecurityProvidersSupport.class), "addVerifiedSecurityProvider", String.class, Object.class);
        guest.invoke(add, guestProviderRegistrations, guest.asGuestString(name), result);
    }

    private void registerProvider(DuringAnalysisAccess access, Provider provider, JavaConstant explicitInstance) {
        if (usedProviders.add(provider)) {
            registerForReflection(provider.getClass());
            /* Trigger initialization of lazy field java.security.Provider.entrySet. */
            provider.entrySet();
            try {
                Method getVerificationResult = ReflectionUtil.lookupMethod(jceSecurityClass, "getVerificationResult", Provider.class);
                /*
                 * Trigger initialization of JceSecurity.verificationResults used by
                 * JceSecurity.canUseProvider() at runtime to check whether a provider is properly
                 * signed and can be used by JCE. It does that via jar verification which we cannot
                 * support. See also Target_javax_crypto_JceSecurity.
                 */
                Object result = getVerificationResult.invoke(null, provider);
                if (providerCache != null) {
                    providerCache.registerUsed(provider, explicitInstance);
                } else {
                    /*
                     * Note that after verification, we move the result to a separate structure
                     * since we don't want to keep the provider object in the image heap.
                     *
                     * The verification result can be either null, in case of success, or an
                     * Exception, in case of failure. Null is interpreted as Boolean.TRUE at
                     * runtime, signifying successful verification.
                     */
                    String providerName = provider.getName();
                    LayeredSecurityProvidersSupport support = LayeredSecurityProvidersSupport.currentLayer();
                    Object verificationResult = result instanceof Exception ? result : Boolean.TRUE;
                    support.addVerifiedSecurityProvider(providerName, verificationResult);
                    if (guestProviderRegistrations != null) {
                        recordGuestProviderVerification(providerName, verificationResult);
                    }

                    /*
                     * If this provider is not yet loaded via the service loading mechanism, we need
                     * to manually prepare reflection metadata now, so that service loading works at
                     * runtime (see sun.security.jca.ProviderConfig.doLoadProvider).
                     */
                    String providerFQName = provider.getClass().getName();
                    if (support.isSecurityProviderNotLoaded(providerFQName)) {
                        Set<String> registeredProviders = new HashSet<>(); // noEconomicSet(unimplemented)
                        ServiceLoaderFeature.registerProviderForRuntimeReflectionAccess(access, providerFQName, registeredProviders);
                        ServiceLoaderFeature.registerProviderForRuntimeResourceAccess(access.getApplicationClassLoader().getUnnamedModule(), Provider.class.getName(), registeredProviders);
                    }
                }
            } catch (ReflectiveOperationException ex) {
                throw VMError.shouldNotReachHere(ex);
            }
        }
    }

    private void registerService(DuringAnalysisAccess a, Service service, JavaConstant explicitInstance) {
        TypeResult<Class<?>> serviceClassResult = loader.findClass(service.getClassName());
        if (serviceClassResult.isPresent()) {
            try (TracingAutoCloseable _ = trace(service)) {
                registerForReflection(serviceClassResult.get());

                Class<?> ctrParamClass = ctrParamClassAccessor.apply(service.getType());
                if (ctrParamClass != null) {
                    registerForReflection(ctrParamClass);
                    trace("Registered service constructor parameter class: %s", ctrParamClass.getName());
                }

                if (isSignature(service) || isCipher(service) || isKeyAgreement(service)) {
                    for (String keyClassName : getSupportedKeyClasses(service)) {
                        loader.findClass(keyClassName).ifPresent(SecurityServicesFeature::registerForReflection);
                    }
                }
                if (isKeyStore(service) && service.getAlgorithm().equals(JKS)) {
                    registerJks(loader);
                }
                if (isCertificateFactory(service) && service.getAlgorithm().equals(X509)) {
                    registerX509Extensions(a);
                }
                registerProvider(a, service.getProvider(), explicitInstance);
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
    private static void registerJks(ImageClassLoader loader) {
        Class<?> javaKeyStoreJks = loader.findClassOrFail("sun.security.provider.JavaKeyStore$JKS");
        registerForReflection(javaKeyStoreJks);
        trace("Registered KeyStore.JKS implementation class: %s", javaKeyStoreJks.getName());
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
        Map<String, Object> map = ReflectionUtil.readStaticField(OIDMap.class, "nameMap");
        for (String name : map.keySet()) {
            try {
                Class<?> extensionClass = OIDMap.getClass(name);
                assert sun.security.x509.Extension.class.isAssignableFrom(extensionClass);
                registerForReflection(extensionClass);
                trace("Registered X.509 extension class: %s", extensionClass.getName());
            } catch (CertificateException e) {
                throw VMError.shouldNotReachHere(e);
            }
        }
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
    public void afterHeapLayout(AfterHeapLayoutAccess access) {
        SecurityServicesPrinter.endTracing();
    }

    private static void registerForReflection(Class<?> clazz) {
        RuntimeReflection.register(clazz);
        RuntimeReflection.register(clazz.getConstructors());
    }

    private static boolean isSignature(Service s) {
        return s.getType().equals(SIGNATURE_SERVICE);
    }

    private static boolean isCipher(Service s) {
        return s.getType().equals(CIPHER_SERVICE);
    }

    private static boolean isKeyAgreement(Service s) {
        return s.getType().equals(KEY_AGREEMENT_SERVICE);
    }

    private static boolean isKeyStore(Service s) {
        return s.getType().equals(KEY_STORE);
    }

    private static boolean isCertificateFactory(Service s) {
        return s.getType().equals(CERTIFICATE_FACTORY);
    }

    private static String[] getSupportedKeyClasses(Service s) {
        assert isSignature(s) || isCipher(s) || isKeyAgreement(s);
        String supportedKeyClasses = s.getAttribute("SupportedKeyClasses");
        if (supportedKeyClasses != null) {
            return supportedKeyClasses.split("\\|");
        }
        return emptyStringArray;
    }

    private static void trace(String format, Object... args) {
        SecurityServicesPrinter.trace((indent) -> indent + String.format(format + "%n", args));
    }

    abstract static class TracingAutoCloseable implements AutoCloseable {
        /** Without declaring close() javac complains that the try-with-resource needs a catch. */
        @Override
        public abstract void close();
    }

    private static TracingAutoCloseable trace(Service service) {
        return new TracingAutoCloseable() {
            {
                SecurityServicesPrinter.trace((indent) -> String.format("%s%s%n", indent, asString(service)));
                indent();
            }

            @Override
            public void close() {
                dedent();
            }
        };
    }

    private static TracingAutoCloseable trace(DuringAnalysisAccess a, ResolvedJavaMethod trigger, String serviceType) {
        return new TracingAutoCloseable() {
            {
                indent();
                SecurityServicesPrinter.trace((indent) -> {
                    DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
                    AnalysisMethod analysisMethod = access.asAnalysisMethod(trigger);
                    String msg = String.format("Service factory method %s is reachable.%n", analysisMethod.asStackTraceElement(0));
                    msg += String.format("%sAnalysis parsing context: %s", indent, ReportUtils.parsingContext(analysisMethod, indent + "    "));
                    msg += String.format("%sReachability of %s service type API triggers registration of following services:%n", indent, serviceType);
                    return msg;
                });
                indent();
            }

            @Override
            public void close() {
                dedent();
                dedent();
                trace("");
            }
        };
    }

    private static String asString(Service s) {
        String str = "";
        str += "Type: " + s.getType() + ", ";
        str += "Provider: " + s.getProvider().getName() + ", ";
        str += "Algorithm: " + s.getAlgorithm() + ", ";
        str += "Class: " + s.getClassName();
        if (isSignature(s) || isCipher(s) || isKeyAgreement(s)) {
            str += ", " + "SupportedKeyClasses: " + Arrays.toString(getSupportedKeyClasses(s));
        }
        return str;
    }

    static class SecurityServicesPrinter {
        private static final int INDENT = 4;
        private static final boolean enabled = Options.TraceSecurityServices.getValue();
        private static final SecurityServicesPrinter instance = enabled ? new SecurityServicesPrinter() : null;

        private final PrintWriter writer;
        private int indent = 0;

        SecurityServicesPrinter() {
            File reportFile = reportFile(SubstrateOptions.reportsPath());
            System.out.println("# Printing security services automatic registration to: " + reportFile);
            try {
                writer = new PrintWriter(new FileWriter(reportFile));
            } catch (IOException e) {
                throw VMError.shouldNotReachHere(e);
            }
        }

        static void trace(Function<String, String> strFunction) {
            if (enabled) {
                String indent = "";
                if (instance.indent > 0) {
                    indent = String.format("%" + instance.indent + "s", " ");
                }
                instance.writer.print(strFunction.apply(indent));
            }
        }

        static void indent() {
            if (enabled) {
                instance.indent += INDENT;
            }
        }

        static void dedent() {
            if (enabled) {
                instance.indent -= INDENT;
            }
        }

        static void endTracing() {
            if (enabled) {
                instance.writer.close();
            }
        }

        private static File reportFile(String reportsPath) {
            return ReportUtils.reportFile(reportsPath, "security_services", "txt");
        }
    }
}
