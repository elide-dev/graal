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
#ifndef _COSMO_SOURCE
#define _COSMO_SOURCE
#endif
#include <dlfcn.h>
#include <errno.h>
#include <sys/prctl.h>
#include "libc/dce.h"

/* Cosmopolitan provides this Linux system call in libcosmo, outside the syscall() emulation. */
extern int sys_set_tid_address(int* tid);

void* svm_cosmo_dlopen(const char* name, int mode) {
    /*
     * On Linux, the first call into the host loader starts its libc on the calling thread.
     * glibc installs its own clear_child_tid address, even if loading the library then fails.
     * Preserve the address that the thread's creator supplied to clone. Otherwise the kernel
     * wakes the wrong futex on exit and pthread_join can wait forever. This matters when the
     * first System.load runs in a new main thread. Keep the loader's errno and error state.
     */
    int* joinAddress = NULL;
    if (IsLinux()) {
        int saved = errno;
        if (prctl(PR_GET_TID_ADDRESS, &joinAddress, 0L, 0L, 0L) != 0) {
            joinAddress = NULL;
        }
        errno = saved;
    }
    void* handle = cosmo_dlopen(name, mode);
    if (joinAddress != NULL) {
        int saved = errno;
        int* current;
        if (prctl(PR_GET_TID_ADDRESS, &current, 0L, 0L, 0L) == 0 && current != joinAddress) {
            sys_set_tid_address(joinAddress);
        }
        errno = saved;
    }
    return handle;
}
#endif
