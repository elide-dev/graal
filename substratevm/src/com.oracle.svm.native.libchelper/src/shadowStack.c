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
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

/* From <asm/prctl.h>, which older headers lack. */
#define SVM_ARCH_SHSTK_STATUS 0x5005
/* From <asm/unistd_64.h> and <asm/mman.h> (Linux 6.6 and later). */
#define SVM_NR_MAP_SHADOW_STACK 453
#define SVM_SHADOW_STACK_SET_TOKEN 0x1
#define SVM_PAGE_SIZE 4096UL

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

/*
 * Continuation shadow stacks (see ContinuationShadowStackAllocator). The functions below are only
 * called while a shadow stack is active for the calling thread.
 *
 * Restore tokens: rstorssp [A] switches to the shadow stack whose token is at A (SSP = A) and
 * consumes the token; the following saveprevssp leaves a token for the shadow stack that was left at
 * (old SSP - 8) and pops, so that SSP = A + 8. map_shadow_stack(SHADOW_STACK_SET_TOKEN) creates a
 * mapping with one token at its top - 8. No instruction writes a token at any other address, so new
 * tokens are carried into place by walking SSP upwards with incsspq from a scratch mapping directly
 * below the chunk ("minting"). The sequences are those measured by the probes recorded in
 * docs/CFI.md. Signals are blocked while SSP is away from the calling thread's own shadow stack:
 * signal delivery pushes onto the current shadow stack and would overwrite tokens or entries there.
 */

static long svm_map_shadow_stack(uintptr_t addr, unsigned long size) {
    return syscall(SVM_NR_MAP_SHADOW_STACK, addr, size, SVM_SHADOW_STACK_SET_TOKEN);
}

/*
 * Finds free address space of size bytes at an address aligned to align, with at least gap unmapped
 * bytes below it for scratch mappings, and maps mapSize bytes of shadow stack (with a token at
 * mapSize - 8) at its start. Returns the address, or a negative errno value.
 */
static long svm_shstk_map_at_free(unsigned long size, unsigned long gap, unsigned long align, unsigned long mapSize) {
    for (int attempt = 0; attempt < 16; attempt++) {
        unsigned long reserve = gap + size + align;
        void *probe = mmap(NULL, reserve, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
        if (probe == MAP_FAILED) {
            return -errno;
        }
        munmap(probe, reserve);
        uintptr_t base = ((uintptr_t) probe + gap + align - 1) & ~(uintptr_t) (align - 1);
        /* A non-zero address is mapped with MAP_FIXED_NOREPLACE: another thread may have taken it. */
        long result = svm_map_shadow_stack(base, mapSize);
        if (result == (long) base) {
            return result;
        }
        if (result >= 0) {
            munmap((void *) result, mapSize);
            return -EINVAL;
        }
        if (errno != EEXIST) {
            return -errno;
        }
    }
    return -EEXIST;
}

/*
 * Maps a shadow stack chunk of size bytes (with a token at its top - 8) at an address aligned to
 * align, with at least gap unmapped bytes below it for scratch mappings. Returns the address of the
 * chunk, or a negative errno value.
 */
long svm_shstk_map_chunk(unsigned long size, unsigned long gap, unsigned long align) {
    return svm_shstk_map_at_free(size, gap, align, size);
}

/*
 * Chunks of mapped segments: each slot is its own shadow stack mapping, with its own kernel token
 * at its top - 8, mapped right above the previous slot of the chunk. Adjacent shadow stack
 * mappings merge into one VMA. Nothing walks over the slots, so only the pages that are used become
 * resident.
 *
 * Maps the first slot (slotSize bytes) of a chunk of chunkSize bytes of free address space aligned
 * to align. Returns the address of the chunk, or a negative errno value.
 */
long svm_shstk_map_first_segment(unsigned long chunkSize, unsigned long slotSize, unsigned long align) {
    return svm_shstk_map_at_free(chunkSize, 0, align, slotSize);
}

/*
 * Maps count slots of slotSize bytes at addr, addr + slotSize, ..., each with its token at its top
 * - 8. Stops at the first slot that cannot be mapped (the address space is taken). Returns the
 * number of slots mapped.
 */
int svm_shstk_map_segments(unsigned long addr, unsigned long slotSize, int count) {
    int mapped = 0;
    for (; mapped < count; mapped++) {
        uintptr_t slot = addr + mapped * slotSize;
        if (svm_map_shadow_stack(slot, slotSize) != (long) slot) {
            break;
        }
    }
    return mapped;
}

/* Discards the contents of size bytes of shadow stack pages at addr (they read as zero afterwards). */
void svm_shstk_discard(unsigned long addr, unsigned long size) {
    madvise((void *) addr, size, MADV_DONTNEED);
}

/* Unmaps a chunk mapped by svm_shstk_map_chunk. Returns 0 or errno. */
int svm_shstk_unmap(unsigned long addr, unsigned long size) {
    return munmap((void *) addr, size) == 0 ? 0 : errno;
}

/*
 * Moves SSP to the token at token (rstorssp + saveprevssp: SSP = token + 8), walks SSP up to top,
 * and switches back to the calling thread's shadow stack, which leaves a token (top | 1) at top - 8.
 * The walk must only cross shadow stack pages. No call or ret may happen while away.
 */
static void svm_walk_and_return(uintptr_t token, uintptr_t top) {
    uintptr_t words = (top - (token + 8)) / 8;
    __asm__ volatile(
        "rdsspq %%r10\n\t"             /* r10 = home SSP */
        "rstorssp (%[tok])\n\t"
        "saveprevssp\n\t"              /* SSP = token + 8, home token at r10 - 8 */
        "1: cmpq $255, %[n]\n\t"
        "jbe 2f\n\t"
        "movq $255, %%r11\n\t"
        "incsspq %%r11\n\t"
        "subq $255, %[n]\n\t"
        "jmp 1b\n\t"
        "2: testq %[n], %[n]\n\t"
        "jz 3f\n\t"
        "incsspq %[n]\n\t"
        "3: leaq -8(%%r10), %%r11\n\t"
        "rstorssp (%%r11)\n\t"
        "saveprevssp\n\t"              /* SSP = home, token top | 1 at top - 8 */
        : [n] "+r"(words)
        : [tok] "r"(token)
        : "r10", "r11", "memory", "cc");
}

/*
 * Creates tokens at tops[i] - 8 for i < count, for slots of the chunk at chunkBase (chunkBase < tops[i]
 * <= chunkBase + chunk size; the slots must be unused). For token i, a scratch shadow stack page is
 * mapped at chunkBase - (i + 1) * 4096, directly below the previous one, and its kernel token is
 * walked up to tops[i]. All scratch pages are unmapped at the end. Returns the number of tokens
 * created (the first ones of tops), or a negative errno value if none could be created.
 */
int svm_shstk_mint(unsigned long chunkBase, const unsigned long *tops, int count) {
    sigset_t all;
    sigset_t old;
    sigfillset(&all);
    pthread_sigmask(SIG_SETMASK, &all, &old);
    int mapped = 0;
    int error = 0;
    for (; mapped < count; mapped++) {
        uintptr_t scratch = chunkBase - (mapped + 1) * SVM_PAGE_SIZE;
        if (svm_map_shadow_stack(scratch, SVM_PAGE_SIZE) != (long) scratch) {
            error = errno;
            break;
        }
    }
    for (int i = 0; i < mapped; i++) {
        /* The kernel token of scratch page i is at its top - 8. */
        svm_walk_and_return(chunkBase - i * SVM_PAGE_SIZE - 8, tops[i]);
    }
    if (mapped > 0) {
        munmap((void *) (chunkBase - mapped * SVM_PAGE_SIZE), mapped * SVM_PAGE_SIZE);
    }
    pthread_sigmask(SIG_SETMASK, &old, NULL);
    return mapped > 0 ? mapped : -(error != 0 ? error : EINVAL);
}

/*
 * Turns the slot with a token at token (the token that a yield left below the frozen entries) back
 * into a free slot with its token at top - 8, without running anything on it.
 */
void svm_shstk_rearm(unsigned long token, unsigned long top) {
    sigset_t all;
    sigset_t old;
    sigfillset(&all);
    pthread_sigmask(SIG_SETMASK, &all, &old);
    svm_walk_and_return(token, top);
    pthread_sigmask(SIG_SETMASK, &old, NULL);
}

#endif
