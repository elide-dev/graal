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
package com.oracle.graal.pointsto.flow;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Locate optional classifiers without adding SDK files to the application's search paths. */
final class RoteClassifiers {
    static final String INDEX = "-rote-index.jar";
    static final String METHODS = "-rote-methods.jar";

    private final Map<String, Set<Path>> listed = new HashMap<>();
    private final Map<String, Set<Path>> bundled = new HashMap<>();

    RoteClassifiers(List<Path> paths, Path maven) {
        paths.forEach(path -> add(listed, path));
        if (maven != null && Files.isDirectory(maven)) {
            try (var stream = Files.walk(maven, 8)) {
                var iterator = stream.iterator();
                int remaining = 8192;
                while (iterator.hasNext()) {
                    if (--remaining < 0) {
                        bundled.clear();
                        break;
                    }
                    add(bundled, iterator.next());
                }
            } catch (IOException | UncheckedIOException e) {
                bundled.clear();
            }
        }
    }

    private static void add(Map<String, Set<Path>> table, Path path) {
        if (path.getFileName() != null) {
            String name = path.getFileName().toString();
            if ((name.endsWith(INDEX) || name.endsWith(METHODS)) && Files.isRegularFile(path)) {
                table.computeIfAbsent(name, ignored -> new HashSet<>()).add(path);
            }
        }
    }

    // A file name can only suggest a candidate. RoteDependency and RoteMethodPack verify the
    // actual binary digest. Do not silently retry a stale explicit classifier with a bundled one.
    Path find(Path binary, String suffix) throws IOException {
        if (binary.getFileName() == null) {
            return null;
        }
        String file = binary.getFileName().toString();
        if (!file.endsWith(".jar") || file.endsWith(INDEX) || file.endsWith(METHODS)) {
            return null;
        }
        String name = file.substring(0, file.length() - 4) + suffix;
        Path sibling = binary.resolveSibling(name);
        if (Files.isRegularFile(sibling)) {
            return sibling;
        }
        Set<Path> candidates = listed.getOrDefault(name, bundled.get(name));
        if (candidates == null) {
            return null;
        }
        if (candidates.size() != 1) {
            throw new IOException("Ambiguous Rote classifier " + name);
        }
        return candidates.iterator().next();
    }
}
