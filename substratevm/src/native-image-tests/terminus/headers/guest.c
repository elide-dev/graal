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

#include <signal.h>
#include <stdio.h>
#include "guest_api.h"

#ifdef CHECK_BUILTIN_JNI
#include <jni.h>
__attribute__((visibility("hidden"))) jint JNICALL Java_headers_GuestBuiltin_increment(JNIEnv *env, jclass type, jint value) {
    return value + 1;
}
#endif

int main(void) {
    graal_isolatethread_t *thread;
    /* Executables install a SIGPIPE handler. A library must leave the client's disposition alone. */
    if (signal(SIGPIPE, SIG_DFL) == SIG_ERR) {
        return 1;
    }
    if (graal_create_isolate(NULL, NULL, &thread) != 0) {
        return 1;
    }
    if (signal(SIGPIPE, SIG_DFL) != SIG_DFL) {
        fputs("Unexpected SIGPIPE handler after isolate creation\n", stderr);
        return 1;
    }
    uint32_t (*checked)(graal_isolatethread_t *, const char *, guest_token) = guest_add;
    int value = guest_close(thread, guest_open(thread, 7));
    uint32_t result = checked(thread, "A", guest_token_of(thread, value));
#ifdef CHECK_BUILTIN_JNI
    if (guest_increment(thread, result) != 73) {
        return 1;
    }
#endif
    if (graal_tear_down_isolate(thread) != 0 || result != 72) {
        return 1;
    }
    puts("Guest C header and isolate checks passed");
    return 0;
}
