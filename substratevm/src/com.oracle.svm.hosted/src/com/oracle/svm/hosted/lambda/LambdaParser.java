/*
 * Copyright (c) 2024, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.lambda;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import com.oracle.graal.pointsto.phases.NoClassInitializationPlugin;
import com.oracle.svm.hosted.reflect.GuestClassQueries;
import com.oracle.svm.shared.util.ClassUtil;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.GuestAccess;
import com.oracle.svm.util.JVMCIReflectionUtil;
import com.oracle.svm.util.OriginalClassProvider;

import jdk.graal.compiler.bytecode.BytecodeStream;
import jdk.graal.compiler.bytecode.Bytecodes;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.graph.iterators.NodeIterable;
import jdk.graal.compiler.java.BytecodeParser;
import jdk.graal.compiler.java.GraphBuilderPhase;
import jdk.graal.compiler.java.LambdaUtils;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.IntrinsicContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.nodes.spi.CoreProviders;
import jdk.graal.compiler.options.OptionValues;
import jdk.graal.compiler.phases.OptimisticOptimizations;
import jdk.graal.compiler.phases.tiers.HighTierContext;
import jdk.graal.compiler.printer.GraalDebugHandlersFactory;
import jdk.graal.compiler.replacements.MethodHandlePlugin;
import jdk.vm.ci.meta.ConstantPool.BootstrapMethodInvocation;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.MetaUtil;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.UnresolvedJavaType;

public class LambdaParser {
    private static final Class<?> DIRECT_METHOD_HANDLE_CLASS = ReflectionUtil.lookupClass(false, "java.lang.invoke.DirectMethodHandle");

    private static final ConcurrentHashMap<ResolvedJavaType, CaptureSites> captureSitesByCapturingClass = new ConcurrentHashMap<>();

    public static List<ResolvedJavaType> getLambdaClassesInClass(ResolvedJavaType declaringClass, List<ResolvedJavaType> implementedInterfaces) {
        List<ResolvedJavaType> result = new ArrayList<>();
        for (ResolvedJavaMethod method : GuestClassQueries.methods(declaringClass, true)) {
            result.addAll(getLambdaClassesInMethod(method, implementedInterfaces));
        }
        return result;
    }

    public static List<ResolvedJavaType> getLambdaClassesInMethod(ResolvedJavaMethod method, List<ResolvedJavaType> implementedInterfaces) {
        StructuredGraph graph = createMethodGraph(method, new OptionValues(OptionValues.newOptionMap()));
        NodeIterable<ConstantNode> constantNodes = ConstantNode.getConstantNodes(graph);
        List<ResolvedJavaType> lambdaClasses = new ArrayList<>();
        for (ConstantNode cNode : constantNodes) {
            ResolvedJavaType lambdaClass = getLambdaClassFromConstantNode(cNode);
            if (lambdaClass != null && implementedInterfaces.stream().allMatch(i -> i.isAssignableFrom(lambdaClass))) {
                lambdaClasses.add(lambdaClass);
            }
        }
        return lambdaClasses;
    }

    /**
     * Create a {@link StructuredGraph} using {@link LambdaGraphBuilderPhase.LambdaBytecodeParser},
     * a simple {@link BytecodeParser}.
     */
    public static StructuredGraph createMethodGraph(ResolvedJavaMethod method, OptionValues options) {
        GraphBuilderPhase lambdaParserPhase = new LambdaParser.LambdaGraphBuilderPhase();
        DebugContext.Description description = new DebugContext.Description(method, ClassUtil.getUnqualifiedName(method.getClass()) + ":" + method.getName());
        DebugContext debug = new DebugContext.Builder(options, new GraalDebugHandlersFactory(GuestAccess.get().getSnippetReflection())).description(description).build();

        HighTierContext context = new HighTierContext(GuestAccess.get().getProviders(), null, OptimisticOptimizations.NONE);
        StructuredGraph graph = new StructuredGraph.Builder(debug.getOptions(), debug)
                        .method(method)
                        .recordInlinedMethods(false)
                        .build();
        try (DebugContext.Scope _ = debug.scope("ParsingToMaterializeLambdas")) {
            lambdaParserPhase.apply(graph, context);
        } catch (Throwable e) {
            throw debug.handle(e);
        }
        return graph;
    }

    public static Stream<? extends ResolvedJavaMethod> allExecutablesDeclaredInClass(ResolvedJavaType t) {
        return Stream.concat(Stream.concat(
                        Arrays.stream(t.getDeclaredMethods(false)),
                        Arrays.stream(t.getDeclaredConstructors(false))),
                        t.getClassInitializer() == null ? Stream.empty() : Stream.of(t.getClassInitializer()));
    }

    /**
     * Get the lambda class represented by the constant, if it can be identified from its captured
     * method handle or receiver.
     */
    public static ResolvedJavaType getLambdaClassFromConstantNode(ConstantNode constantNode) {
        return getLambdaType((JavaConstant) constantNode.getValue());
    }

    private static ResolvedJavaType getLambdaType(JavaConstant constant) {
        GuestAccess guest = GuestAccess.get();
        CoreProviders providers = guest.getProviders();
        ResolvedJavaType constantType = providers.getMetaAccess().lookupJavaType(constant);
        if (constantType == null) {
            return null;
        }
        for (ResolvedJavaField field : constantType.getInstanceFields(true)) {
            String name = field.getName();
            if (!name.equals("member") && !name.equals("argL0")) {
                continue;
            }
            JavaConstant value = providers.getConstantReflection().readFieldValue(field, constant);
            if (value == null || value.isNull()) {
                continue;
            }
            ResolvedJavaType type = name.equals("member") ? memberDeclaringType(value, providers) : providers.getMetaAccess().lookupJavaType(value);
            if (type != null && LambdaUtils.isLambdaType(type)) {
                return type;
            }
        }
        return null;
    }

    public static ResolvedJavaType getDirectMethodHandleDeclaringType(JavaConstant handle, CoreProviders providers) {
        ResolvedJavaType directMethodHandleType = providers.getMetaAccess().lookupJavaType(DIRECT_METHOD_HANDLE_CLASS);
        ResolvedJavaField memberField = JVMCIReflectionUtil.getUniqueDeclaredField(directMethodHandleType, "member");
        JavaConstant member = providers.getConstantReflection().readFieldValue(memberField, handle);
        return member == null || member.isNull() ? null : memberDeclaringType(member, providers);
    }

    /** Read MemberName.getDeclaringClass in the same universe as the method-handle constant. */
    private static ResolvedJavaType memberDeclaringType(JavaConstant member, CoreProviders providers) {
        ResolvedJavaType memberType = providers.getMetaAccess().lookupJavaType(member);
        if (!memberType.toClassName().equals("java.lang.invoke.MemberName")) {
            return null;
        }
        ResolvedJavaField clazz = JVMCIReflectionUtil.getUniqueDeclaredField(memberType, "clazz");
        JavaConstant mirror = providers.getConstantReflection().readFieldValue(clazz, member);
        return mirror == null || mirror.isNull() ? null : providers.getConstantReflection().asJavaType(mirror);
    }

    /**
     * Returns the {@code invokedynamic} site that created {@code lambdaClass}, or {@code null} if
     * no site can be found or resolved. This can happen when the lambda was created by invoking a
     * lambda metafactory directly or when an {@code invokedynamic} site cannot be linked.
     */
    public static String findLambdaCaptureSite(Class<?> lambdaClass) {
        return findLambdaCaptureSite(GuestAccess.get().lookupType(lambdaClass));
    }

    static String findLambdaCaptureSite(ResolvedJavaType lambdaType) {
        if (!LambdaUtils.isLambdaType(lambdaType)) {
            throw VMError.shouldNotReachHere("Expected a lambda type: " + lambdaType.toClassName());
        }
        return captureSitesByCapturingClass.computeIfAbsent(capturingType(lambdaType), LambdaParser::findLambdaCaptureSites).lookup(lambdaType);
    }

    /** Resolve relative to the lambda so same-named classes in different loaders stay distinct. */
    public static ResolvedJavaType capturingType(ResolvedJavaType lambdaType) {
        String descriptor = MetaUtil.toInternalName(LambdaUtils.capturingClass(lambdaType.toClassName()));
        return UnresolvedJavaType.create(descriptor).resolve(lambdaType);
    }

    public static Class<?> findLambdaClassForCaptureSite(Class<?> capturingClass, String captureSite) {
        ResolvedJavaType capturingType = GuestAccess.get().lookupType(capturingClass);
        ResolvedJavaType lambdaType = captureSitesByCapturingClass.computeIfAbsent(capturingType, LambdaParser::findLambdaCaptureSites).lookupLambdaClass(captureSite);
        return OriginalClassProvider.getJavaClass(lambdaType);
    }

    private static CaptureSites findLambdaCaptureSites(ResolvedJavaType capturingType) {
        try {
            capturingType.link();
        } catch (Throwable e) {
            /*
             * The types are linked on AnalysisType construction anyway, so it can be linked here.
             * Any exception is ignored for the same reason as in AnalysisType.
             */
        }

        Map<String, BootstrapMethodInvocation> invocationsBySite = new HashMap<>();
        for (ResolvedJavaMethod method : allExecutablesDeclaredInClass(capturingType).filter(m -> m.getCode() != null).toList()) {
            for (BytecodeStream stream = new BytecodeStream(method.getCode()); stream.currentBCI() < stream.endBCI(); stream.next()) {
                if (stream.currentBC() != Bytecodes.INVOKEDYNAMIC) {
                    continue;
                }
                int bci = stream.currentBCI();
                String captureSite = method.format("%H.%n(%P)%R") + "@" + bci;
                BootstrapMethodInvocation bootstrapInvocation;
                int cpi = stream.readCPI4();
                try {
                    bootstrapInvocation = method.getConstantPool().lookupBootstrapMethodInvocation(cpi, Bytecodes.INVOKEDYNAMIC);
                } catch (LinkageError e) {
                    /*
                     * An unresolved site cannot identify a lambda during this build. Lookup by
                     * lambda class can use the fallback name, while lookup by a persisted site
                     * fails with a diagnostic that includes the requested site.
                     */
                    continue;
                }
                if (bootstrapInvocation == null) {
                    throw VMError.shouldNotReachHere("Missing bootstrap method invocation for " + method.format("%H.%n(%P)%R") + "@" + bci);
                }

                invocationsBySite.put(captureSite, bootstrapInvocation);
            }
        }

        return new CaptureSites(invocationsBySite);
    }

    private record CaptureSites(Map<String, BootstrapMethodInvocation> invocationsBySite, ConcurrentHashMap<String, BootstrapMethodInvocation> pendingInvocationsBySite,
                    ConcurrentHashMap<String, String> sitesByLambdaClassName) {
        CaptureSites(Map<String, BootstrapMethodInvocation> invocationsBySite) {
            this(invocationsBySite, new ConcurrentHashMap<>(invocationsBySite), new ConcurrentHashMap<>());
        }

        String lookup(ResolvedJavaType lambdaClass) {
            /*
             * We scope this cache to the capturing class and its loader to avoid collisions between
             * same-named lambda classes from different loaders. Within that scope, full lambda
             * names identify the classes without relying on their identity hashes. Layered builds
             * give generated classes stable identity hashes, so many lambdas in one capturing class
             * can have the same hash, making Class-keyed cache operations linear.
             */
            String lambdaClassName = lambdaClass.toClassName();
            String cachedCaptureSite = sitesByLambdaClassName.get(lambdaClassName);
            if (cachedCaptureSite != null) {
                return cachedCaptureSite;
            }

            /* Resolved sites never change; only retry sites that have not linked yet. */
            for (Map.Entry<String, BootstrapMethodInvocation> entry : pendingInvocationsBySite.entrySet()) {
                String currentCaptureSite = entry.getKey();
                JavaConstant bootstrapConstant = entry.getValue().lookup();
                if (bootstrapConstant == null) {
                    continue;
                }
                ResolvedJavaType foundLambdaClass = getLambdaType(bootstrapConstant);
                if (foundLambdaClass == null) {
                    pendingInvocationsBySite.remove(currentCaptureSite);
                    continue;
                }
                String previousCaptureSite = sitesByLambdaClassName.putIfAbsent(foundLambdaClass.toClassName(), currentCaptureSite);
                if (previousCaptureSite != null && !previousCaptureSite.equals(currentCaptureSite)) {
                    throw VMError.shouldNotReachHere("Multiple capture sites found for lambda class " + lambdaClass.toClassName() + ": " + previousCaptureSite + " and " + currentCaptureSite);
                }
                pendingInvocationsBySite.remove(currentCaptureSite);
            }
            /* Another scanning thread may have published the requested mapping. */
            return sitesByLambdaClassName.get(lambdaClassName);
        }

        ResolvedJavaType lookupLambdaClass(String captureSite) {
            BootstrapMethodInvocation bootstrapInvocation = invocationsBySite.get(captureSite);
            VMError.guarantee(bootstrapInvocation != null, "Persisted bootstrap method invocation cannot be linked in the extension layer: %s", captureSite);
            bootstrapInvocation.resolve();

            JavaConstant bootstrapConstant = bootstrapInvocation.lookup();
            VMError.guarantee(bootstrapConstant != null, "Could not resolve bootstrap method for capture site %s", captureSite);

            ResolvedJavaType lambdaClass = getLambdaType(bootstrapConstant);
            VMError.guarantee(lambdaClass != null, "Could not resolve lambda class for capture site %s", captureSite);
            sitesByLambdaClassName.put(lambdaClass.toClassName(), captureSite);
            pendingInvocationsBySite.remove(captureSite);
            return lambdaClass;
        }
    }

    static class LambdaGraphBuilderPhase extends GraphBuilderPhase {
        LambdaGraphBuilderPhase() {
            super(buildLambdaParserConfig());
        }

        LambdaGraphBuilderPhase(GraphBuilderConfiguration config) {
            super(config);
        }

        private static GraphBuilderConfiguration buildLambdaParserConfig() {
            GraphBuilderConfiguration.Plugins plugins = new GraphBuilderConfiguration.Plugins(new InvocationPlugins());
            plugins.setClassInitializationPlugin(new NoClassInitializationPlugin());
            plugins.prependNodePlugin(new MethodHandlePlugin(GuestAccess.get().getProviders().getConstantReflection().getMethodHandleAccess(), false));
            return GraphBuilderConfiguration.getDefault(plugins).withEagerResolving(true);
        }

        @Override
        public GraphBuilderPhase copyWithConfig(GraphBuilderConfiguration config) {
            return new LambdaGraphBuilderPhase(config);
        }

        static class LambdaBytecodeParser extends BytecodeParser {
            protected LambdaBytecodeParser(Instance graphBuilderInstance, StructuredGraph graph, BytecodeParser parent, ResolvedJavaMethod method, int entryBCI, IntrinsicContext intrinsicContext) {
                super(graphBuilderInstance, graph, parent, method, entryBCI, intrinsicContext);
            }
        }

        @Override
        protected Instance createInstance(CoreProviders providers, GraphBuilderConfiguration instanceGBConfig, OptimisticOptimizations optimisticOpts, IntrinsicContext initialIntrinsicContext) {
            return new Instance(providers, instanceGBConfig, optimisticOpts, initialIntrinsicContext) {
                @Override
                protected BytecodeParser createBytecodeParser(StructuredGraph graph, BytecodeParser parent, ResolvedJavaMethod method, int entryBCI, IntrinsicContext intrinsicContext) {
                    return new LambdaBytecodeParser(this, graph, parent, method, entryBCI, intrinsicContext);
                }
            };
        }
    }
}
