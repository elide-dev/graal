/*
 * Copyright (c) 2021, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.guest.staging.core.jdk;

import java.io.File;
import java.lang.module.ModuleReference;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarFile;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.FieldValueTransformer;

import com.oracle.svm.shared.BuilderInvoked;
import com.oracle.svm.shared.util.VMError;

/**
 * Redacts file-backed module locations before they reach the image heap. A known module's path
 * becomes {@code /REDACTED/<module-name>}, an unknown path becomes {@code /REDACTED}. Non-file
 * locations such as {@code jrt:/java.base} retain their original objects.
 * <p>
 * The transformer, its lookup tables and the replacement objects all belong to the guest VM.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class ResetModuleReferenceLocation implements FieldValueTransformer {
    private final URI redactedFileURI = URI.create("file:///REDACTED");
    private final Map<URI, String> moduleNameByLocation = new HashMap<>();
    private final Map<String, String> moduleNameByPath = new HashMap<>();

    private ResetModuleReferenceLocation(String[] moduleNames, String[] locations) {
        VMError.guarantee(moduleNames.length == locations.length, "Expected a name for each module location");
        for (int i = 0; i < locations.length; i++) {
            URI location = URI.create(locations[i]);
            moduleNameByLocation.put(location, moduleNames[i]);
            moduleNameByPath.put(Path.of(location).toString(), moduleNames[i]);
        }
    }

    /** The builder supplies the names and file URIs from the image module path in matching order. */
    @BuilderInvoked
    public static ResetModuleReferenceLocation create(String[] moduleNames, String[] locations) {
        return new ResetModuleReferenceLocation(moduleNames, locations);
    }

    @Override
    public Object transform(Object receiver, Object originalValue) {
        if (originalValue instanceof JarFile) {
            /*
             * ModuleReferences.JarModuleReader.jf holds native state and file descriptors. The
             * runtime module path can restore this cache before jar-backed resource access.
             */
            return null;
        }
        return switch (originalValue) {
            case null -> null;
            case String path -> redactPath(receiver, path);
            case File file -> new File(redactPath(receiver, file.getPath()));
            case Path path -> "file".equalsIgnoreCase(path.getFileSystem().provider().getScheme())
                            ? path.getFileSystem().getPath(redactPath(receiver, path.toString()))
                            : path;
            case URI uri -> redactURI(receiver, uri);
            case URL url -> redactURL(receiver, url);
            default -> throw VMError.shouldNotReachHere("Unexpected module location type %s", originalValue.getClass());
        };
    }

    private String redactPath(Object receiver, String path) {
        return redactedLocation(receiver, moduleNameByPath.get(path)).getPath();
    }

    private URI redactURI(Object receiver, URI uri) {
        if (!"file".equalsIgnoreCase(uri.getScheme())) {
            return uri;
        }
        return redactedLocation(receiver, moduleNameByLocation.get(uri));
    }

    private URL redactURL(Object receiver, URL url) {
        URI original;
        try {
            original = url.toURI();
        } catch (IllegalArgumentException | URISyntaxException e) {
            return url;
        }
        URI redacted = redactURI(receiver, original);
        if (redacted == original) {
            return url;
        }
        try {
            return redacted.toURL();
        } catch (MalformedURLException e) {
            throw VMError.shouldNotReachHere("Failed to create redacted URL for " + redacted, e);
        }
    }

    private URI redactedLocation(Object receiver, String moduleNameByValue) {
        String name = receiver instanceof ModuleReference reference ? reference.descriptor().name() : moduleNameByValue;
        return name == null ? redactedFileURI : URI.create("file:///REDACTED/" + name);
    }
}
