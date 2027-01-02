/*
 * Copyright (c) 2024, 2027, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.graalvm.shadowed.com.ibm.icu;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.module.ModuleReader;
import java.lang.module.ResolvedModule;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeResourceAccess;
import org.graalvm.shadowed.com.ibm.icu.impl.ICUData;
import org.graalvm.shadowed.com.ibm.icu.util.LocaleAvailability;
import org.graalvm.shadowed.org.tukaani.xz.FinishableWrapperOutputStream;
import org.graalvm.shadowed.org.tukaani.xz.LZMA2Options;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;

public class ICU4JFeature implements Feature {

    /***
     * Only compress larger than this number of bytes. We want to avoid compressing tiny files:
     * simply not worth any overhead for the negligible potential savings.
     */
    private static final int MIN_SIZE_TO_COMPRESS = 512;
    /**
     * Only compress if compressedSize / uncompressedSize <= {@link #GOOD_ENOUGH_COMPRESSION_RATIO}.
     */
    private static final double GOOD_ENOUGH_COMPRESSION_RATIO = 0.9;
    /**
     * Use a smaller-than-default dictionary size. Results in lower decoder memory consumption at
     * the cost of slightly worse compression ratio.
     */
    static final int DICT_SIZE = 64 * 1024;

    static final int MAGIC = 0xAB02;
    // The first byte after the magic is otherwise an LZMA2 preset (0 through 9).
    static final int DEFLATE = 0xff;

    /**
     * Date and number formatting load these shared tables even when only one locale is requested.
     * Use the JDK's fast inflater for them. Keep the smaller LZMA2 representation for the many
     * locale-specific bundles. Never consult the build machine's locale or time zone here.
     */
    private static boolean useDeflate(String name) {
        String prefix = "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/";
        if (!name.startsWith(prefix)) {
            return false;
        }
        return switch (name.substring(prefix.length())) {
            case "root.res", "pool.res", "supplementalData.res", "res_index.res", "numberingSystems.res", "keyTypeData.res", "langInfo.res",
                            "zoneinfo64.res", "timezoneTypes.res", "metaZones.res", "curr/root.res", "curr/pool.res", "curr/supplementalData.res", "zone/root.res", "zone/pool.res" -> true;
            default -> false;
        };
    }

    private static OutputStream compressor(ByteArrayOutputStream output, int preset) throws IOException {
        if (preset == DEFLATE) {
            return new DeflaterOutputStream(output);
        }
        var opts = new LZMA2Options(preset);
        opts.setDictSize(DICT_SIZE);
        return opts.getOutputStream(new FinishableWrapperOutputStream(output));
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private record ResourceEntry(List<String> classNames, String resourcePath, String... inventoryMethods) {
        ResourceEntry(String className, String resourcePath) {
            this(List.of(className), resourcePath);
        }

        Object[] triggers(BeforeAnalysisAccess access) {
            List<Object> triggers = new ArrayList<>();
            for (String name : classNames) {
                triggers.add(Objects.requireNonNull(access.findClassByName(name), name));
            }
            // An image can query an inventory without constructing the corresponding ICU service.
            for (String name : inventoryMethods) {
                try {
                    triggers.add(LocaleAvailability.class.getMethod(name));
                } catch (NoSuchMethodException e) {
                    throw new AssertionError(e);
                }
            }
            return triggers.toArray();
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        List<ResourceEntry> resourcePatterns = List.of(
                        new ResourceEntry(List.of("org.graalvm.shadowed.com.ibm.icu.util.UResourceBundle"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/[^/]*\\.(?:res|lst)$", "formatting", "pluralRules", "segmentation"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.charset.CharsetMBCS",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/.*\\.cnv$"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.UCharacterName",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/unames\\.icu$"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.coll.CollationRoot",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/coll/ucadata\\.icu$"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.coll.CollationLoader",
                                        "org.graalvm.shadowed.com.ibm.icu.text.Collator"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/coll/[^/]*\\.res$"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.charset.UConverterAlias",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/cnvalias\\.icu$"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.TimeZoneNamesImpl",
                                        "org.graalvm.shadowed.com.ibm.icu.impl.TimeZoneGenericNames",
                                        "org.graalvm.shadowed.com.ibm.icu.text.TimeZoneFormat"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/zone/.*"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.ICURegionDataTables",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/region/.*"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.ICULangDataTables",
                                        "org.graalvm.shadowed.com.ibm.icu.util.LocaleData"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/lang/.*"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.ICUCurrencyDisplayInfoProvider",
                                        "org.graalvm.shadowed.com.ibm.icu.impl.ICUCurrencyMetaInfo"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/curr/.*"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.util.MeasureUnit",
                                        "org.graalvm.shadowed.com.ibm.icu.text.MeasureFormat",
                                        "org.graalvm.shadowed.com.ibm.icu.text.TimeUnitFormat",
                                        "org.graalvm.shadowed.com.ibm.icu.impl.number.LongNameHandler"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/unit/.*"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.text.TransliteratorRegistry",
                                        "org.graalvm.shadowed.com.ibm.icu.text.Transliterator"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/translit/.*"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.text.RuleBasedNumberFormat",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/rbnf/.*"),
                        new ResourceEntry(List.of(
                                        "org.graalvm.shadowed.com.ibm.icu.text.BreakIteratorFactory",
                                        "org.graalvm.shadowed.com.ibm.icu.impl.breakiter.DictionaryBreakEngine",
                                        "org.graalvm.shadowed.com.ibm.icu.impl.SimpleFilteredSentenceBreakIterator$Builder"),
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/brkitr/.*", "segmentation"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.text.SpoofChecker$SpoofData$DefaultData",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/confusables\\.cfu"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.text.StringPrep",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/[^/]*\\.spp"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.Normalizer2Impl",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/data/icudata/[^/]*\\.nrm"),
                        new ResourceEntry(
                                        "org.graalvm.shadowed.com.ibm.icu.impl.duration.impl.ResourceBasedPeriodFormatterDataService",
                                        "org/graalvm/shadowed/com/ibm/icu/impl/duration/impl/data/.*"));

        for (var e : resourcePatterns) {
            access.registerReachabilityHandler(acc -> addCompressedResources(List.of(e.resourcePath())), e.triggers(access));
        }
    }

    private void addCompressedResources(List<String> patterns) {
        Class<?> refClass = ICUData.class;
        Module module = refClass.getModule();
        ModuleLayer layer = module.getLayer();
        try {
            if (layer != null) {
                // named module, i.e. module-path dependency
                Optional<ResolvedModule> resolvedModule = layer.configuration().findModule(module.getName());
                try (ModuleReader reader = resolvedModule.get().reference().open()) {
                    Stream<String> entryStream = reader.list();
                    addCompressedResources(patterns, module, entryStream, name -> reader.open(name).get());
                }
            } else {
                // unnamed module, i.e. class-path dependency
                URL urlClassPath = refClass.getClassLoader().getResource(refClass.getName().replace('.', '/').concat(".class"));
                if (urlClassPath != null && urlClassPath.getProtocol().equals("jar")) {
                    String jarFilePath = URI.create(urlClassPath.getPath()).getPath();
                    int separatorIndex = jarFilePath.indexOf("!/");
                    if (separatorIndex != -1) {
                        jarFilePath = jarFilePath.substring(0, separatorIndex);
                        try (JarFile jf = new JarFile(jarFilePath)) {
                            Stream<String> entryStream = jf.stream().map(JarEntry::getName);
                            addCompressedResources(patterns, module, entryStream, name -> jf.getInputStream(jf.getJarEntry(name)));
                        }
                    } else {
                        throw new IllegalArgumentException(jarFilePath);
                    }
                } else {
                    throw new IllegalArgumentException(
                                    "ICU4J module needs to be to either be on the module path or in a jar file on the native image builder class path." +
                                                    " Found URL: " + urlClassPath);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void addCompressedResources(List<String> patterns, Module module, Stream<String> entryStream, ThrowingFunction<String, InputStream, IOException> openResource) throws IOException {
        byte[] magic = new byte[]{(byte) ICU4JFeature.MAGIC, (byte) (ICU4JFeature.MAGIC >>> 8)};
        List<Pattern> compiledPatterns = patterns.stream().map(Pattern::compile).toList();
        Stream<String> filteredEntries = entryStream.filter(s -> !s.endsWith("/") && !s.endsWith(".class"));
        for (Iterator<String> iterator = filteredEntries.iterator(); iterator.hasNext();) {
            String name = iterator.next();
            if (compiledPatterns.stream().anyMatch(pattern -> pattern.matcher(name).matches())) {
                ByteArrayOutputStream compressedOutput = new ByteArrayOutputStream();
                byte[] data = null;
                boolean keepUncompressed = false;
                do {
                    try (InputStream resourceInput = openResource.apply(name)) {
                        // available() is a hint for skipping small resources, not a size guarantee.
                        if (keepUncompressed || resourceInput.available() <= MIN_SIZE_TO_COMPRESS) {
                            data = resourceInput.readAllBytes();
                            if (data.length >= magic.length && Arrays.equals(data, 0, magic.length, magic, 0, magic.length)) {
                                throw new IllegalStateException("Uncompressed data must not start with compressed header bytes");
                            }
                        } else {
                            int preset = useDeflate(name) ? DEFLATE : LZMA2Options.PRESET_DEFAULT;
                            compressedOutput.write(magic);
                            compressedOutput.write(preset);
                            compressedOutput.write(preset == DEFLATE ? 0 : Integer.numberOfTrailingZeros(DICT_SIZE));
                            int sizeOffset = compressedOutput.size();
                            compressedOutput.write(new byte[Integer.BYTES]);
                            int uncompressedSize;
                            try (OutputStream output = compressor(compressedOutput, preset)) {
                                uncompressedSize = Math.toIntExact(resourceInput.transferTo(output));
                            }
                            byte[] compressed = compressedOutput.toByteArray();
                            ByteBuffer.wrap(compressed).order(ByteOrder.LITTLE_ENDIAN).putInt(sizeOffset, uncompressedSize);
                            if (compressed.length > GOOD_ENOUGH_COMPRESSION_RATIO * uncompressedSize) {
                                keepUncompressed = true;
                                continue;
                            }
                            data = compressed;
                        }
                    }
                } while (data == null);
                RuntimeResourceAccess.addResource(module, name, data);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingFunction<T, R, E extends Throwable> {
        R apply(T t) throws E;
    }
}

/** Let ICUBinary allocate the destination once instead of growing it from 128 bytes. */
final class ICUInflaterInputStream extends InflaterInputStream {
    private final int size;

    ICUInflaterInputStream(InputStream input, int size) {
        super(input);
        this.size = size;
    }

    @Override
    public int available() throws IOException {
        return super.available() == 0 ? 0 : Math.max(0, size - (int) inf.getBytesWritten());
    }
}

@TargetClass(value = org.graalvm.shadowed.com.ibm.icu.impl.ICUData.class)
final class Target_org_graalvm_shadowed_com_ibm_icu_impl_ICUData {
    @Substitute
    private static InputStream getResourceStream(ClassLoader loader, Class<?> root, String resourceName) {
        Class<?> refClass = root;
        if (refClass == null && loader == ICUData.class.getClassLoader()) {
            refClass = ICUData.class;
        }
        boolean uncompressed = false;
        do {
            InputStream inputStream;
            if (refClass != null) {
                inputStream = refClass.getResourceAsStream(resourceName);
            } else {
                inputStream = loader.getResourceAsStream(resourceName);
            }
            if (inputStream == null) {
                return null;
            }
            if (uncompressed) {
                return inputStream;
            }
            try {
                byte[] expected = new byte[]{(byte) ICU4JFeature.MAGIC, (byte) (ICU4JFeature.MAGIC >> 8)};
                byte[] hdr = new byte[expected.length];
                int nBytes = inputStream.read(hdr);
                if (nBytes >= expected.length && Arrays.equals(hdr, 0, expected.length, expected, 0, expected.length)) {
                    int preset = inputStream.read();
                    int dictSize = inputStream.read();
                    int uncompressedSize = inputStream.read() |
                                    (inputStream.read() << 8) |
                                    (inputStream.read() << 16) |
                                    (inputStream.read() << 24);
                    if (preset == ICU4JFeature.DEFLATE) {
                        return new ICUInflaterInputStream(inputStream, uncompressedSize);
                    }
                    var opts = new LZMA2Options(preset);
                    opts.setDictSize(1 << dictSize);
                    return opts.getInputStream(inputStream);
                } else {
                    // Resource is not compressed. Reopen and return the original input stream.
                    uncompressed = true;
                    inputStream.close();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } while (true);
    }
}

/*
 * JapaneseCalendar initialization can populate both caches while analysis parses their readers.
 * Start with empty caches regardless of analysis order and resolve the default zone at run time.
 */
@TargetClass(org.graalvm.shadowed.com.ibm.icu.util.TimeZone.class)
final class Target_org_graalvm_shadowed_com_ibm_icu_util_TimeZone {
    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset) private static volatile org.graalvm.shadowed.com.ibm.icu.util.TimeZone defaultZone;
}

@TargetClass(org.graalvm.shadowed.com.ibm.icu.impl.ZoneMeta.class)
final class Target_org_graalvm_shadowed_com_ibm_icu_impl_ZoneMeta {
    @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset) private static String[] ZONEIDS;
}
