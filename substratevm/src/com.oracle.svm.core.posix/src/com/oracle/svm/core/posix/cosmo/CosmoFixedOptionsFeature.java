/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2026, 2026, Elide Technologies, Inc. All rights reserved.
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
package com.oracle.svm.core.posix.cosmo;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues.Origin;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;

@AutomaticallyRegisteredFeature
public class CosmoFixedOptionsFeature implements InternalFeature {

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return CosmoLibCSupplier.isSelected();
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        UserError.guarantee(SubstrateOptions.getPageSize() == 4096, "Cosmopolitan libc requires a 4096-byte page size on AMD64.");
        UserError.guarantee(SubstrateOptions.hasFramePointerSlot(), "Cosmopolitan libc requires frame pointers.");
        if (!SubstrateGCOptions.ReservedAddressSpaceSize.hasBeenSet()) {
            SubstrateGCOptions.ReservedAddressSpaceSize.update(1L << 30, Origin.BuildTime);
        }
        UserError.guarantee(SubstrateGCOptions.ReservedAddressSpaceSize.getValue() != 0, "Cosmopolitan libc requires a nonzero ReservedAddressSpaceSize.");
    }
}
