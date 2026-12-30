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

package probe;

import org.graalvm.nativeimage.hosted.Feature.BeforeAnalysisAccess;

import com.oracle.svm.core.annotate.Inject;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.TargetClass;

/** Look up a plain alias before either the original class or the alias adding a field. */
final class GuestAliases {
    static final class Model {
    }

    @TargetClass(Model.class)
    static final class Target_probe_GuestAliases_Model_First {
    }

    @TargetClass(Model.class)
    static final class Target_probe_GuestAliases_Model_Injected {
        @Inject @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.Reset) int extra;
    }

    @TargetClass(Model.class)
    static final class Target_probe_GuestAliases_Model_Last {
    }

    static void register(BeforeAnalysisAccess access) {
        // Exercise aliases discovered on both sides of the field injection.
        access.registerAsUsed(Target_probe_GuestAliases_Model_First.class);
        access.registerAsUsed(Target_probe_GuestAliases_Model_Last.class);
        access.registerAsUsed(Model.class);
        access.registerAsUsed(Target_probe_GuestAliases_Model_Injected.class);
    }

    static void check() {
        Object instance = new Model();
        if (!Target_probe_GuestAliases_Model_First.class.isInstance(instance) || !Target_probe_GuestAliases_Model_Last.class.isInstance(instance)) {
            throw new AssertionError("Aliases do not share the original type");
        }
        Target_probe_GuestAliases_Model_Injected view = (Target_probe_GuestAliases_Model_Injected) instance;
        if (view.extra != 0) {
            throw new AssertionError("Unexpected initial value for the injected field");
        }
    }
}
