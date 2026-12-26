/*
 * Copyright (c) 2022, 2022, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2022, 2022, Alibaba Group Holding Limited. All rights reserved.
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

package com.oracle.graal.pointsto.standalone.test;

import static org.junit.Assume.assumeTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.oracle.graal.pointsto.standalone.StandaloneOptions;
import com.oracle.graal.pointsto.standalone.test.classes.ClassEqualityCase;

/**
 * Verifies standalone analysis report emission using {@link ClassEqualityCase} as a small input.
 */
public class StandaloneAnalysisReportTest extends StandaloneAnalysisTest {
    private static final String REPORTS_PATH_OPTION = "-H:" + StandaloneOptions.StandaloneAnalysisReportsPath.getName() + "=";

    /*
     * Takes an arbitrary small fixture because the report tests care about emitted files rather
     * than about any fixture-specific reachability nuance.
     */
    private static final Class<?> TEST_CLASS = ClassEqualityCase.class;

    /**
     * Owns report-output directories for this test class so each report scenario gets an isolated
     * temporary root without relying on the shared harness temp-directory bookkeeping.
     */
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void testMethodFlowProfileDisabled() {
        assertNull(createAnalysis(TEST_CLASS, "-H:-PrintMethodFlowProfile").getMethodFlowProfile());
    }

    @Test
    public void testMethodFlowProfile() throws IOException {
        Path root = temporaryFolder.getRoot().toPath();
        runAnalysis(TEST_CLASS, REPORTS_PATH_OPTION + root, "-H:+PrintMethodFlowProfile");
        Path report;
        try (var files = Files.list(root.resolve("reports"))) {
            var profiles = files.filter(path -> path.getFileName().toString().startsWith("method_flow_profile_")).toList();
            assertEquals(1, profiles.size());
            report = profiles.getFirst();
        }
        var lines = Files.readAllLines(report);
        assertTrue(lines.getFirst().startsWith("origin,attempts,built,stored,forced_reparses,parses,graph_"));
        long built = 0;
        long parses = 0;
        for (String row : lines.subList(1, lines.size())) {
            // Code source URLs may contain commas. The remaining columns are all numeric.
            String[] values = row.substring(row.lastIndexOf('"') + 2).split(",");
            assertEquals(19, values.length);
            long attempts = Long.parseLong(values[0]);
            long count = Long.parseLong(values[1]);
            long parseCount = Long.parseLong(values[4]);
            assertTrue(attempts > 0 || parseCount > 0);
            parses += parseCount;
            assertTrue(count >= 0 && count <= attempts);
            built += count;
            // StandaloneHost does not retain analyzed graphs.
            assertEquals(0, Long.parseLong(values[2]));
            assertEquals(0, Long.parseLong(values[17]));
            for (int i = 5; i < values.length; i += 2) {
                assertTrue(Long.parseLong(values[i]) >= 0);
                assertTrue(Long.parseLong(values[i + 1]) >= -1);
            }
        }
        assertTrue(built > 0);
        assertTrue(parses > 0);
    }

    /**
     * Verifies that analyzing {@link ClassEqualityCase} with report generation enabled writes at
     * least one call-tree report file.
     *
     * This checks the standalone report plumbing rather than a specific reachability fact: the
     * analysis must honor the configured reports path, create the reports directory, and emit
     * output into it.
     */
    @Test
    public void testPrintAnalysisCallTree() {
        Path testTmpDir = temporaryFolder.getRoot().toPath();
        runAnalysis(TEST_CLASS,
                        REPORTS_PATH_OPTION + testTmpDir,
                        "-H:+PrintAnalysisCallTree");
        File reportDir = testTmpDir.resolve("reports").toFile();
        assertTrue(reportDir.isDirectory());
        File[] reportFiles = reportDir.listFiles();
        assertTrue(reportFiles.length > 0);
    }

    /**
     * Verifies object-tree report generation for {@link ClassEqualityCase} under the unified
     * standalone heap model.
     */
    @Test
    public void testPrintAnalysisObjectTree() {
        assumeTrue("Object-tree reporting currently requires host VMAccess because Espresso external JVMCI cannot materialize Class objects for report formatting.",
                        "host".equals(System.getProperty("com.oracle.graal.pointsto.standalone.vmaccess.name")));
        Path testTmpDir = temporaryFolder.getRoot().toPath();
        runAnalysis(TEST_CLASS,
                        REPORTS_PATH_OPTION + testTmpDir,
                        "-H:+PrintImageObjectTree");
        File reportDir = testTmpDir.resolve("reports").toFile();
        assertTrue(reportDir.isDirectory());
        File[] reportFiles = reportDir.listFiles();
        assertTrue(reportFiles.length > 0);
    }
}
