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
package com.oracle.svm.test.junit.hosted;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.oracle.svm.core.thread.ContinuationShadowStackAllocator;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator.Backend;
import com.oracle.svm.core.thread.ContinuationShadowStackAllocator.Slot;

/**
 * Bookkeeping of {@link ContinuationShadowStackAllocator} against a fake backend that simulates
 * shadow stack mappings and restore tokens (no shadow stack hardware needed).
 */
public class ContinuationShadowStackAllocatorTest {

    private static final long CHUNK = ContinuationShadowStackAllocator.CHUNK_SIZE;

    /**
     * Simulates mappings and token words. Tokens are created only where the kernel or minting
     * would create them, and rearming checks that the token it consumes is valid.
     */
    static final class FakeBackend implements Backend {
        final Map<Long, Long> words = new HashMap<>();
        final Set<Long> mapped = new HashSet<>();
        long nextBase = 0x7f00_0000_0000L;
        int mapCalls;
        int unmapCalls;
        int mintCalls;
        int rearmCalls;
        int failMapsAfter = Integer.MAX_VALUE;
        int mintLimit = Integer.MAX_VALUE;

        @Override
        public long mapChunk(long size, long gap, long align) {
            assertEquals(CHUNK, size);
            assertTrue(gap >= ContinuationShadowStackAllocator.MINT_BATCH * ContinuationShadowStackAllocator.PAGE_SIZE);
            if (mapCalls >= failMapsAfter) {
                return -12; /* ENOMEM */
            }
            mapCalls++;
            long base = nextBase + gap;
            base = (base + align - 1) & -align;
            nextBase = base + size;
            mapped.add(base);
            words.put(base + size - 8, (base + size) | 1);
            return base;
        }

        @Override
        public void unmapChunk(long base, long size) {
            assertTrue("unmap of an unmapped chunk", mapped.remove(base));
            unmapCalls++;
            words.keySet().removeIf(a -> a >= base && a < base + size);
        }

        @Override
        public int mint(long chunkBase, long[] tops, int count) {
            assertTrue(mapped.contains(chunkBase));
            assertTrue(count <= ContinuationShadowStackAllocator.MINT_BATCH);
            mintCalls++;
            int n = Math.min(count, mintLimit);
            for (int i = 0; i < n; i++) {
                long top = tops[i];
                assertTrue(top > chunkBase && top <= chunkBase + CHUNK);
                assertFalse("minting over an existing token", words.containsKey(top - 8));
                words.put(top - 8, top | 1);
            }
            return n == 0 ? -12 : n;
        }

        @Override
        public void rearm(long token, long top) {
            rearmCalls++;
            assertEquals("rearm of an invalid token", Long.valueOf((token + 8) | 1), words.remove(token));
            words.put(top - 8, top | 1);
        }

        @Override
        public long readWord(long address) {
            return words.getOrDefault(address, 0L);
        }

        /** What mounting a slot and running on it does to its token. */
        void consume(long token) {
            assertTrue("switch to an invalid token", words.remove(token) != null);
        }

        /** What a yield at depth n leaves behind: a token below n entries. */
        long freeze(Slot slot, int entries) {
            long ssp = slot.getTop() - 8L * entries;
            long token = ssp - 8;
            words.put(token, ssp | 1);
            return token;
        }

        /** What a completion leaves behind. */
        void complete(Slot slot) {
            words.put(slot.getTop() - 8, slot.getTop() | 1);
        }
    }

    @Test
    public void allocatesDistinctSlotsAndMintsInBatches() {
        FakeBackend backend = new FakeBackend();
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, 2048, 16, 1);
        int perChunk = (int) (CHUNK / 2048);
        List<Slot> slots = new ArrayList<>();
        Set<Long> tops = new HashSet<>();
        for (int i = 0; i < perChunk + 10; i++) {
            Slot slot = allocator.allocate();
            assertNotNull(slot);
            backend.consume(slot.getFreeToken());
            assertTrue(tops.add(slot.getTop()));
            assertEquals(slot.getTop() - 2048, slot.getBottom());
            slots.add(slot);
        }
        assertEquals(2, allocator.getChunkCount());
        assertEquals(2, backend.mapCalls);
        /* The kernel token covers the topmost slot of each chunk; the rest is minted in batches. */
        assertEquals(perChunk - 1 + ContinuationShadowStackAllocator.MINT_BATCH, allocator.getMintedTokens());
        long expectedMints = (perChunk - 1 + ContinuationShadowStackAllocator.MINT_BATCH - 1) / ContinuationShadowStackAllocator.MINT_BATCH + 1;
        assertEquals(expectedMints, allocator.getMintCalls());
        assertEquals(perChunk + 10, allocator.getUsedSlots());
    }

    @Test
    public void completedAndAbandonedSlotsAreReused() {
        FakeBackend backend = new FakeBackend();
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, 1024, 4, 1);
        Slot a = allocator.allocate();
        backend.consume(a.getFreeToken());
        Slot b = allocator.allocate();
        backend.consume(b.getFreeToken());

        /* a completes, b is abandoned while frozen at a depth of 20 entries. */
        backend.complete(a);
        allocator.release(a);
        b.setFrozenToken(backend.freeze(b, 20));
        b.run(); /* the cleanup action */
        assertEquals(1, backend.rearmCalls);
        assertEquals(1, allocator.getRearmed());
        assertEquals(0, b.getFrozenToken());
        /* Releasing twice (completion followed by a cleanup action) has no effect. */
        allocator.release(b);
        b.run();
        assertEquals(1, backend.rearmCalls);
        assertEquals(0, allocator.getUsedSlots());

        Set<Long> reused = new HashSet<>();
        for (int i = 0; i < 2; i++) {
            Slot s = allocator.allocate();
            backend.consume(s.getFreeToken());
            reused.add(s.getTop());
        }
        assertEquals(Set.of(a.getTop(), b.getTop()), reused);
        assertEquals(1, allocator.getChunkCount());
    }

    @Test
    public void emptyChunksAreTrimmedWithHysteresis() {
        FakeBackend backend = new FakeBackend();
        int slotSize = 64 * 1024;
        int perChunk = (int) (CHUNK / slotSize);
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, slotSize, 100, 2);
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < perChunk * 5; i++) {
            Slot s = allocator.allocate();
            backend.consume(s.getFreeToken());
            slots.add(s);
        }
        assertEquals(5, allocator.getChunkCount());
        for (Slot s : slots) {
            backend.complete(s);
            allocator.release(s);
        }
        assertEquals(0, allocator.getUsedSlots());
        assertEquals(2, allocator.getChunkCount());
        assertEquals(3, backend.unmapCalls);
        assertEquals(2, backend.mapped.size());
        /* The kept chunks are reused before new ones are mapped. */
        for (int i = 0; i < perChunk * 2; i++) {
            backend.consume(allocator.allocate().getFreeToken());
        }
        assertEquals(5, backend.mapCalls);
        backend.consume(allocator.allocate().getFreeToken());
        assertEquals(6, backend.mapCalls);
    }

    @Test
    public void exhaustionReturnsNull() {
        FakeBackend backend = new FakeBackend();
        int slotSize = 512 * 1024;
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, slotSize, 2, 0);
        for (int i = 0; i < 2 * CHUNK / slotSize; i++) {
            backend.consume(allocator.allocate().getFreeToken());
        }
        assertNull("chunk budget exhausted", allocator.allocate());

        FakeBackend failing = new FakeBackend();
        failing.failMapsAfter = 0;
        ContinuationShadowStackAllocator noMappings = new ContinuationShadowStackAllocator(failing, 2048, 10, 0);
        assertNull("map_shadow_stack fails", noMappings.allocate());
        assertEquals(1, noMappings.getMapFailures());
    }

    @Test
    public void partialAndFailedMintsAreTolerated() {
        FakeBackend backend = new FakeBackend();
        backend.mintLimit = 3;
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, 2048, 10, 0);
        for (int i = 0; i < 1 + 3 + 3; i++) {
            backend.consume(allocator.allocate().getFreeToken());
        }
        assertEquals(1, allocator.getChunkCount());
        backend.mintLimit = 0;
        /* Minting fails: the chunk is not used for minting again, a new chunk is mapped. */
        Slot s = allocator.allocate();
        assertNotNull(s);
        backend.consume(s.getFreeToken());
        assertEquals(2, allocator.getChunkCount());
    }

    @Test
    public void corruptedTokenIsDetected() {
        FakeBackend backend = new FakeBackend();
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, 2048, 10, 0);
        /* Keeps the chunk mapped. */
        backend.consume(allocator.allocate().getFreeToken());
        Slot s = allocator.allocate();
        /* Mounted, then released without restoring the token of a free slot. */
        backend.consume(s.getFreeToken());
        allocator.release(s);
        assertThrows(IllegalStateException.class, allocator::allocate);
    }

    @Test
    public void rejectsBadSlotSizes() {
        FakeBackend backend = new FakeBackend();
        assertThrows(IllegalArgumentException.class, () -> new ContinuationShadowStackAllocator(backend, 3000, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new ContinuationShadowStackAllocator(backend, 256, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new ContinuationShadowStackAllocator(backend, (int) CHUNK, 1, 0));
    }
}
