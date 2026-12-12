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
        long expectedChunkSize = CHUNK;
        int expectedMintBatch = ContinuationShadowStackAllocator.MINT_BATCH;
        int segmentMapCalls;
        int segmentLimit = Integer.MAX_VALUE;
        int discardCalls;
        final Map<Long, Long> unmappedSizes = new HashMap<>();

        @Override
        public long mapChunk(long size, long gap, long align) {
            assertEquals(expectedChunkSize, size);
            assertTrue(gap >= expectedMintBatch * ContinuationShadowStackAllocator.PAGE_SIZE);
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
        public long mapFirstSegment(long chunkSize, long slotSize, long align) {
            assertEquals(expectedChunkSize, chunkSize);
            if (mapCalls >= failMapsAfter) {
                return -12; /* ENOMEM */
            }
            mapCalls++;
            long base = (nextBase + align - 1) & -align;
            nextBase = base + chunkSize;
            mapped.add(base);
            words.put(base + slotSize - 8, (base + slotSize) | 1);
            return base;
        }

        @Override
        public int mapSegments(long address, long slotSize, int count) {
            assertTrue(count > 0 && count <= expectedMintBatch);
            segmentMapCalls++;
            int n = Math.min(count, segmentLimit);
            for (int i = 0; i < n; i++) {
                long top = address + (i + 1) * slotSize;
                assertFalse("mapping over an existing token", words.containsKey(top - 8));
                words.put(top - 8, top | 1);
            }
            return n;
        }

        @Override
        public void discard(long address, long size) {
            discardCalls++;
            words.keySet().removeIf(a -> a >= address && a < address + size);
        }

        @Override
        public void unmapChunk(long base, long size) {
            assertTrue("unmap of an unmapped chunk", mapped.remove(base));
            unmappedSizes.put(base, size);
            unmapCalls++;
            words.keySet().removeIf(a -> a >= base && a < base + size);
        }

        @Override
        public int mint(long chunkBase, long[] tops, int count) {
            assertTrue(mapped.contains(chunkBase));
            assertTrue(count > 0 && count <= expectedMintBatch);
            mintCalls++;
            int n = Math.min(count, mintLimit);
            for (int i = 0; i < n; i++) {
                long top = tops[i];
                assertTrue(top > chunkBase && top <= chunkBase + expectedChunkSize);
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

    /** Large segments: 64 KiB slots in 16 MiB chunks, minted 4 at a time. */
    @Test
    public void largeSlotsInLargeChunks() {
        FakeBackend backend = new FakeBackend();
        long chunk = 16L * 1024 * 1024;
        backend.expectedChunkSize = chunk;
        backend.expectedMintBatch = 4;
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, chunk, 64 * 1024, 4, new ContinuationShadowStackAllocator.Budget(2), 1);
        int perChunk = 256;
        List<Slot> slots = new ArrayList<>();
        Set<Long> tops = new HashSet<>();
        for (int i = 0; i < 2 * perChunk; i++) {
            Slot slot = allocator.allocate();
            assertNotNull("slot " + i, slot);
            assertEquals(64 * 1024, slot.getTop() - slot.getBottom());
            assertTrue(tops.add(slot.getTop()));
            backend.consume(slot.getFreeToken());
            slots.add(slot);
        }
        assertNull("budget of 2 mappings", allocator.allocate());
        assertEquals(2, backend.mapCalls);
        /* 255 minted tokens per chunk (the kernel created one), 4 per call. */
        assertEquals(2 * 64, backend.mintCalls);
        for (Slot slot : slots) {
            backend.complete(slot);
            allocator.release(slot);
        }
        assertEquals("one empty chunk kept", 1, allocator.getChunkCount());
    }

    /** Huge segments: one slot per mapping, whose token the kernel creates; no minting. */
    @Test
    public void dedicatedMappings() {
        FakeBackend backend = new FakeBackend();
        backend.expectedChunkSize = 1L << 20;
        backend.expectedMintBatch = 0;
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, 1L << 20, 1 << 20, 0, new ContinuationShadowStackAllocator.Budget(3), 1);
        Slot a = allocator.allocate();
        Slot b = allocator.allocate();
        Slot c = allocator.allocate();
        assertNotNull(a);
        assertNotNull(b);
        assertNotNull(c);
        assertNull(allocator.allocate());
        assertEquals(0, backend.mintCalls);
        assertEquals(3, backend.mapCalls);
        /* A frozen huge segment is rearmed when it is released. */
        backend.consume(a.getFreeToken());
        a.setFrozenToken(backend.freeze(a, 100));
        allocator.release(a);
        assertEquals(1, backend.rearmCalls);
        backend.complete(b);
        allocator.release(b);
        assertEquals("only one empty mapping kept", 1, backend.unmapCalls);
        /* The kept mapping of a is reused. */
        Slot again = allocator.allocate();
        assertNotNull(again);
        assertEquals(a.getTop(), again.getTop());
        assertEquals(2, allocator.getBudget().getUsed());
    }

    /**
     * Mapped segments: each slot is its own mapping with a kernel token, mapped bottom-up next to
     * the previous one (no minting walk); released slots discard all but their top page.
     */
    @Test
    public void mappedSegments() {
        FakeBackend backend = new FakeBackend();
        long chunk = 1L << 20;
        int slotSize = 64 * 1024;
        backend.expectedChunkSize = chunk;
        backend.expectedMintBatch = 4;
        ContinuationShadowStackAllocator allocator = new ContinuationShadowStackAllocator(backend, chunk, slotSize, 4, new ContinuationShadowStackAllocator.Budget(3), 0, true);
        assertTrue(allocator.isMappedSegments());
        List<Slot> slots = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Slot slot = allocator.allocate();
            assertNotNull(slot);
            backend.consume(slot.getFreeToken());
            slots.add(slot);
        }
        /* Lowest slot first, the rest in ascending order. */
        for (int i = 0; i < 16; i++) {
            assertEquals(slots.get(0).getBottom() + (long) i * slotSize, slots.get(i).getBottom());
        }
        assertEquals(1, backend.mapCalls);
        assertEquals(0, backend.mintCalls);
        assertEquals("15 slots mapped 4 at a time", 4, backend.segmentMapCalls);
        /* A released slot keeps its token and discards the pages below its top page. */
        Slot first = slots.get(0);
        backend.complete(first);
        allocator.release(first);
        assertEquals(1, backend.discardCalls);
        assertEquals(first.getTop() | 1, backend.readWord(first.getFreeToken()));
        Slot again = allocator.allocate();
        assertEquals(first.getTop(), again.getTop());
        backend.consume(again.getFreeToken());
        slots.set(0, again);
        /* A new chunk; the address space above its second slot is taken: the chunk is closed. */
        Slot next = allocator.allocate();
        backend.consume(next.getFreeToken());
        assertEquals(2, backend.mapCalls);
        backend.segmentLimit = 1;
        Slot second = allocator.allocate();
        backend.consume(second.getFreeToken());
        assertEquals(next.getTop() + slotSize, second.getTop());
        backend.segmentLimit = Integer.MAX_VALUE;
        Slot third = allocator.allocate();
        backend.consume(third.getFreeToken());
        assertEquals("closed chunk not used again", 3, backend.mapCalls);
        /* Only the mapped part of a chunk is unmapped. */
        for (Slot slot : List.of(next, second)) {
            backend.complete(slot);
            allocator.release(slot);
        }
        assertEquals(Long.valueOf(2L * slotSize), backend.unmappedSizes.get(next.getBottom()));
    }

    /** Slots and large segments share the limit of mappings. */
    @Test
    public void sharedBudget() {
        FakeBackend backend = new FakeBackend();
        ContinuationShadowStackAllocator.Budget budget = new ContinuationShadowStackAllocator.Budget(2);
        ContinuationShadowStackAllocator small = new ContinuationShadowStackAllocator(backend, CHUNK, 2048, ContinuationShadowStackAllocator.MINT_BATCH, budget, 0);
        ContinuationShadowStackAllocator other = new ContinuationShadowStackAllocator(backend, CHUNK, 4096, ContinuationShadowStackAllocator.MINT_BATCH, budget, 0);
        Slot s1 = small.allocate();
        Slot o1 = other.allocate();
        assertNotNull(s1);
        assertNotNull(o1);
        assertEquals(2, budget.getUsed());
        /* Both chunks have more slots, but no allocator can map a third chunk. */
        for (int i = 0; i < 1023; i++) {
            assertNotNull(small.allocate());
        }
        assertNull(small.allocate());
        backend.complete(o1);
        other.release(o1);
        assertEquals("trimmed: budget returned", 1, budget.getUsed());
        assertNotNull(small.allocate());
        assertEquals(2, budget.getUsed());
    }

    @Test
    public void rejectsBadChunkConfigurations() {
        FakeBackend backend = new FakeBackend();
        ContinuationShadowStackAllocator.Budget budget = new ContinuationShadowStackAllocator.Budget(1);
        assertThrows(IllegalArgumentException.class, () -> new ContinuationShadowStackAllocator(backend, 3L << 20, 2048, 64, budget, 0));
        assertThrows(IllegalArgumentException.class, () -> new ContinuationShadowStackAllocator(backend, 1L << 20, 1 << 20, 64, budget, 0));
        assertThrows(IllegalArgumentException.class, () -> new ContinuationShadowStackAllocator(backend, 1L << 20, 2048, 0, budget, 0));
    }
}
