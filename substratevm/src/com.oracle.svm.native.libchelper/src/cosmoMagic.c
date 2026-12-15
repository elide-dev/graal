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

#if defined(__COSMOPOLITAN__)
#define _COSMO_SOURCE
#include "libc/calls/calls.h"
#include "libc/cosmo.h"
#include "libc/dce.h"
#include "libc/intrin/kprintf.h"
#include "libc/mem/mem.h"
#include "libc/str/str.h"
#include "libc/sysv/consts/clock.h"
#include "libc/sysv/consts/sa.h"
#include "libc/sysv/consts/sig.h"
#include "libc/runtime/runtime.h"
#include "libc/thread/thread.h"
#include <stdbool.h>

const char *stubTmpDir() {
    return __get_tmpdir();
}

const char *stubExecutableName() {
    return GetProgramExecutableName();
}

bool stubIsXnu() {
    return IsXnu();
}

int stubSA_RESTART() {
    return (int) SA_RESTART;
}

int stubSA_SIGINFO() {
    return (int) SA_SIGINFO;
}

int stubSA_NODEFER() {
    return (int) SA_NODEFER;
}

int stubSIG_BLOCK() {
    return SIG_BLOCK;
}

int stubSIG_UNBLOCK() {
    return SIG_UNBLOCK;
}

int stubSIG_SETMASK() {
    return SIG_SETMASK;
}

int stubCLOCK_MONOTONIC() {
    return CLOCK_MONOTONIC;
}

int stubCLOCK_THREAD_CPUTIME_ID() {
    return CLOCK_THREAD_CPUTIME_ID;
}

#endif
