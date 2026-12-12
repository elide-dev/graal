/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation. Oracle designates this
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

/*
 * CET user shadow stack (SHSTK) support for images built with -H:CFI=HW on Linux AMD64.
 */

#if defined(__linux__) && defined(__x86_64__)

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

/* From <asm/prctl.h>, which older headers lack. */
#define SVM_ARCH_SHSTK_STATUS 0x5005

/* Set in the environment of the re-executed process; see svm_shadow_stack_reexec. */
#define SVM_SHADOW_STACK_REEXEC_ENV "SVM_SHADOW_STACK_REEXEC"
#define SVM_HWCAPS_TUNABLE "glibc.cpu.hwcaps="
#define SVM_SHSTK_HWCAP "SHSTK"

extern char **environ;

/*
 * Returns the shadow stack features enabled for the calling thread (bit 0: shadow stack, bit 1:
 * WRSS), or -1 if the kernel does not support shadow stacks.
 */
long svm_shadow_stack_status(void) {
    unsigned long features = 0;
    if (syscall(SYS_arch_prctl, SVM_ARCH_SHSTK_STATUS, &features) != 0) {
        return -1;
    }
    return (long) features;
}

/*
 * Returns 1 if both the CPU and the kernel support user shadow stacks (the "user_shstk" CPU flag),
 * 0 if not, and -1 if that cannot be determined.
 */
int svm_shadow_stack_supported(void) {
    FILE *f = fopen("/proc/cpuinfo", "r");
    if (f == NULL) {
        return -1;
    }
    char line[8192];
    int result = 0;
    while (fgets(line, sizeof(line), f) != NULL) {
        if (strncmp(line, "flags", 5) == 0) {
            for (char *token = strtok(line + 5, " \t\n:"); token != NULL; token = strtok(NULL, " \t\n:")) {
                if (strcmp(token, "user_shstk") == 0) {
                    result = 1;
                    break;
                }
            }
            break; /* The first processor is representative. */
        }
    }
    fclose(f);
    return result;
}

/* Returns 1 if this process was started by svm_shadow_stack_reexec, and removes the marker. */
int svm_shadow_stack_was_reexecuted(void) {
    if (getenv(SVM_SHADOW_STACK_REEXEC_ENV) == NULL) {
        return 0;
    }
    unsetenv(SVM_SHADOW_STACK_REEXEC_ENV);
    return 1;
}

/*
 * Re-executes the current executable with the same arguments and an environment in which glibc
 * enables the shadow stack at startup: SHSTK is added to the glibc.cpu.hwcaps tunable, keeping all
 * other tunables. A marker variable prevents a second attempt in the new process. Returns errno if
 * the exec failed; does not return otherwise.
 */
int svm_shadow_stack_reexec(char *const argv[]) {
    const char *old = getenv("GLIBC_TUNABLES");
    size_t oldLength = old == NULL ? 0 : strlen(old);
    /* Room for the old value, a separator, the tunable name, ",SHSTK" and the terminator. */
    char *tunables = malloc(oldLength + strlen(SVM_HWCAPS_TUNABLE) + strlen(SVM_SHSTK_HWCAP) + 3);
    if (tunables == NULL) {
        return ENOMEM;
    }
    tunables[0] = '\0';

    /* Tunables are separated by ':'. Find an existing glibc.cpu.hwcaps to extend. */
    const char *hwcaps = NULL;
    for (const char *p = old; p != NULL && *p != '\0';) {
        if (strncmp(p, SVM_HWCAPS_TUNABLE, strlen(SVM_HWCAPS_TUNABLE)) == 0) {
            hwcaps = p;
        }
        const char *next = strchr(p, ':');
        p = next == NULL ? NULL : next + 1;
    }
    if (hwcaps != NULL) {
        const char *end = strchr(hwcaps, ':');
        size_t prefix = (size_t) ((end == NULL ? old + oldLength : end) - old);
        strncat(tunables, old, prefix);
        if (prefix > (size_t) (hwcaps - old) + strlen(SVM_HWCAPS_TUNABLE)) {
            strcat(tunables, ","); /* The tunable already has a value. */
        }
        strcat(tunables, SVM_SHSTK_HWCAP);
        if (end != NULL) {
            strcat(tunables, end);
        }
    } else {
        if (oldLength > 0) {
            strcat(tunables, old);
            strcat(tunables, ":");
        }
        strcat(tunables, SVM_HWCAPS_TUNABLE SVM_SHSTK_HWCAP);
    }

    if (setenv("GLIBC_TUNABLES", tunables, 1) != 0 || setenv(SVM_SHADOW_STACK_REEXEC_ENV, "1", 1) != 0) {
        int error = errno;
        free(tunables);
        return error;
    }
    free(tunables);
    execve("/proc/self/exe", argv, environ);
    return errno;
}

#endif
