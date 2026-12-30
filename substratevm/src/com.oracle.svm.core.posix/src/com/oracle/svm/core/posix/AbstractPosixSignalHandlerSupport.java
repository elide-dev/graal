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
package com.oracle.svm.core.posix;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.GuestImageSingletonSupport;
import com.oracle.svm.core.jdk.SignalHandlerSupport;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.util.GuestAccess;

/** Signal name and number tables shared by the POSIX and Cosmopolitan handlers. */
public abstract class AbstractPosixSignalHandlerSupport implements SignalHandlerSupport {
    private Map<String, Integer> signalNameToSignalNum;
    private boolean[] supportedSignals;

    /** Each VM owns its table. Only names and the target's C signal numbers cross the boundary. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public final void initializeSignals(Map<String, Integer> signals) {
        String[] names = signals.keySet().toArray(String[]::new);
        int[] numbers = Arrays.stream(names).mapToInt(signals::get).toArray();
        installSignalData(names, numbers);
        GuestAccess guest = GuestAccess.get();
        if (guest.isFullyIsolated()) {
            var install = guest.lookupMethod(guest.lookupType(AbstractPosixSignalHandlerSupport.class), "installSignalData", String[].class, int[].class);
            guest.invoke(install, GuestImageSingletonSupport.lookup(getClass()), guest.asGuestStringArray(names), guest.getSnippetReflection().forObject(numbers));
        }
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    private void installSignalData(String[] names, int[] numbers) {
        assert names.length == numbers.length && signalNameToSignalNum == null && supportedSignals == null;
        Map<String, Integer> data = new HashMap<>();
        int maxNumber = 0;
        for (int i = 0; i < names.length; i++) {
            data.put(names[i], numbers[i]);
            maxNumber = Math.max(maxNumber, numbers[i]);
        }
        signalNameToSignalNum = Map.copyOf(data);
        /* Several names can refer to the same signal. Unregister each signal only once. */
        supportedSignals = new boolean[maxNumber + 1];
        for (int number : numbers) {
            supportedSignals[number] = true;
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    protected final boolean[] supportedSignals() {
        return supportedSignals;
    }

    public final int findSignal(String signalName) {
        Integer result = signalNameToSignalNum.get(signalName);
        return result == null ? -1 : result;
    }
}
