/*
 * Copyright (c) 2013, 2020, Oracle and/or its affiliates. All rights reserved.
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

#include <stdint.h>

/* Keep the diagnostics and the byte layout used by the image builder in the same order. */
#define AMD64_CPU_FEATURES(FEATURE) \
  FEATURE(CX8) \
  FEATURE(CMOV) \
  FEATURE(FXSR) \
  FEATURE(HT) \
  FEATURE(MMX) \
  FEATURE(AMD_3DNOW_PREFETCH) \
  FEATURE(SSE) \
  FEATURE(SSE2) \
  FEATURE(SSE3) \
  FEATURE(SSSE3) \
  FEATURE(SSE4A) \
  FEATURE(SSE4_1) \
  FEATURE(SSE4_2) \
  FEATURE(POPCNT) \
  FEATURE(LZCNT) \
  FEATURE(TSC) \
  FEATURE(TSCINV) \
  FEATURE(TSCINV_BIT) \
  FEATURE(AVX) \
  FEATURE(AVX2) \
  FEATURE(AES) \
  FEATURE(ERMS) \
  FEATURE(CLMUL) \
  FEATURE(BMI1) \
  FEATURE(BMI2) \
  FEATURE(RTM) \
  FEATURE(ADX) \
  FEATURE(AVX512F) \
  FEATURE(AVX512DQ) \
  FEATURE(AVX512PF) \
  FEATURE(AVX512ER) \
  FEATURE(AVX512CD) \
  FEATURE(AVX512BW) \
  FEATURE(AVX512VL) \
  FEATURE(SHA) \
  FEATURE(FMA) \
  FEATURE(VZEROUPPER) \
  FEATURE(AVX512_VPOPCNTDQ) \
  FEATURE(AVX512_VPCLMULQDQ) \
  FEATURE(AVX512_VAES) \
  FEATURE(AVX512_VNNI) \
  FEATURE(FLUSH) \
  FEATURE(FLUSHOPT) \
  FEATURE(CLWB) \
  FEATURE(AVX512_VBMI2) \
  FEATURE(AVX512_VBMI) \
  FEATURE(HV) \
  FEATURE(SERIALIZE) \
  FEATURE(RDTSCP) \
  FEATURE(RDPID) \
  FEATURE(FSRM) \
  FEATURE(GFNI) \
  FEATURE(AVX512_BITALG) \
  FEATURE(PKU) \
  FEATURE(OSPKE) \
  FEATURE(CET_IBT) \
  FEATURE(CET_SS) \
  FEATURE(F16C) \
  FEATURE(AVX512_IFMA) \
  FEATURE(AVX_IFMA) \
  FEATURE(APX_F) \
  FEATURE(SHA512) \
  FEATURE(AVX512_FP16) \
  FEATURE(AVX10_1) \
  FEATURE(AVX10_2)

typedef struct {
#define CPU_FEATURE_FIELD(name) uint8_t f##name;
  AMD64_CPU_FEATURES(CPU_FEATURE_FIELD)
#undef CPU_FEATURE_FIELD
} CPUFeatures;
