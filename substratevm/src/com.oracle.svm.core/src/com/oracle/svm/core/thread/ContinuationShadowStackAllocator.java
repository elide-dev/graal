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
package com.oracle.svm.core.thread;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.oracle.svm.shared.Uninterruptible;

/**
 * Allocator of the shadow stacks of continuations (CET shadow stacks, {@code -H:CFI=HW}, see
 * {@link ContinuationShadowStack}). Platform independent bookkeeping on plain {@code long}
 * addresses, so that it can be tested without shadow stack hardware through a fake
 * {@link Backend}.
 * <p>
 * Each mounted continuation runs on its own <em>slot</em>: a small region of a shadow stack
 * mapping. Slots are carved out of <em>chunks</em> (by default of {@link #CHUNK_SIZE} bytes), each a single
 * {@code map_shadow_stack} mapping (one VMA per chunk, not per continuation, so that millions of
 * virtual threads fit into the default {@code vm.max_map_count}). Slot {@code i} of a chunk at
 * {@code base} occupies {@code [base + i * slotSize, base + (i + 1) * slotSize)}; its <em>top</em>
 * is the end of that range.
 * <p>
 * A free slot holds a valid restore token at {@code top - 8} (value {@code top | 1}): switching to
 * it with {@code rstorssp; saveprevssp} lands with an empty slot ({@code SSP = top}). That is also the
 * state that a completed continuation leaves behind. The kernel creates exactly one token per
 * mapping, for the topmost slot; the tokens of the other slots are minted by
 * {@link Backend#mint} in batches, bottom-up. A continuation that is abandoned while frozen
 * (unreachable without completing) leaves a token below its frozen entries instead, which
 * {@link Backend#rearm} turns back into the free shape.
 * <p>
 * A chunk whose slots are all free is unmapped (all its tokens die with it), keeping
 * {@code keepEmptyChunks} empty chunks to avoid mapping churn. When no chunk can be mapped (or the
 * chunk budget is exhausted), {@link #allocate} returns {@code null}, and the continuation runs
 * pinned on the stack of its carrier thread instead.
 * <p>
 * The same allocator serves the larger segments that deep continuations chain to (see
 * {@link ContinuationShadowStack}): slots of 64 KiB in chunks of 16 MiB, and dedicated mappings
 * (one slot per chunk, no minting). Allocators can share a {@link Budget} of mappings.
 * <p>
 * Minting walks the shadow stack pointer over every page between the chunk bottom and the slot
 * top, and the kernel commits every page that a shadow stack access touches: a minted slot is
 * fully resident from the start. That is free for slots that are smaller than a page (all pages
 * of a chunk are used anyway), but would commit all of a 64 KiB segment that is used only a few
 * entries deep. Allocators of {@linkplain #isMappedSegments() mapped segments} (page-sized or
 * larger slots) therefore create each slot with its own {@code map_shadow_stack} mapping, whose
 * token the kernel writes at its top, directly above the previous slot of the chunk: adjacent
 * shadow stack mappings merge into one VMA (measured on Linux 7.0, see docs/CFI.md), so a chunk is
 * still one mapping, and only the pages that are actually used become resident. When such a slot
 * is released, its pages below the top page (which holds the token) are discarded
 * ({@link Backend#discard}).
 */
public final class ContinuationShadowStackAllocator {

    /** Default size of one chunk mapping. */
    public static final long CHUNK_SIZE = 2L * 1024 * 1024;

    /**
     * Default number of tokens minted at once, and of scratch pages mapped below a chunk to do so.
     */
    public static final int MINT_BATCH = 64;

    /** Page size of the scratch mappings used for minting. */
    public static final long PAGE_SIZE = 4096;

    /** Free address space kept below each chunk for the scratch mappings of {@link #MINT_BATCH}. */
    public static final long SCRATCH_GAP = (MINT_BATCH + 1) * PAGE_SIZE;

    /** A limit on the number of mappings, shared by allocators. */
    public static final class Budget {
        private final int max;
        private final AtomicInteger used = new AtomicInteger();

        public Budget(int max) {
            this.max = max;
        }

        boolean tryAcquire() {
            while (true) {
                int current = used.get();
                if (current >= max) {
                    return false;
                }
                if (used.compareAndSet(current, current + 1)) {
                    return true;
                }
            }
        }

        void release() {
            int after = used.decrementAndGet();
            assert after >= 0;
        }

        public int getMax() {
            return max;
        }

        public int getUsed() {
            return used.get();
        }
    }

    /** Operating system operations. All addresses are virtual addresses. */
    public interface Backend {
        /**
         * Maps a shadow stack chunk of {@code size} bytes with a token at its top - 8, aligned to
         * {@code align}, with at least {@code gap} free bytes below it. Returns its address, or a
         * negative value if it cannot be mapped.
         */
        long mapChunk(long size, long gap, long align);

        /** Unmaps a chunk. */
        void unmapChunk(long base, long size);

        /**
         * Creates tokens {@code tops[i] | 1} at {@code tops[i] - 8} for the first {@code count} tops
         * (slots of the chunk at {@code chunkBase}), using scratch mappings below the chunk. Returns
         * the number of tokens created, which may be less than {@code count}.
         */
        int mint(long chunkBase, long[] tops, int count);

        /** Moves the token of a slot from {@code token} back to {@code top - 8}. */
        void rearm(long token, long top);

        /** Reads a word of a shadow stack (shadow stack pages are readable). */
        long readWord(long address);

        /**
         * Maps the first slot ({@code slotSize} bytes, token at its top - 8) of a chunk of
         * {@code chunkSize} bytes at an address aligned to {@code align}, where all of the chunk
         * is free address space. Returns the address of the chunk, or a negative value.
         */
        long mapFirstSegment(long chunkSize, long slotSize, long align);

        /**
         * Maps {@code count} adjacent slots of {@code slotSize} bytes from {@code address} up, each
         * a mapping with its token at its top - 8. Returns the number of slots mapped (the first
         * ones), which may be less than {@code count}.
         */
        int mapSegments(long address, long slotSize, int count);

        /** Discards the contents of {@code size} bytes of shadow stack pages at {@code address}. */
        void discard(long address, long size);
    }

    /**
     * One slot, owned by one continuation from its first mount until it completes or becomes
     * unreachable. Also the cleanup action that frees the slot of an unreachable continuation.
     */
    public static final class Slot implements Runnable {
        private final ContinuationShadowStackAllocator allocator;
        private final Chunk chunk;
        private final int index;
        private final long top;
        /**
         * The token that a yield left below the frozen entries, or 0 while the slot is mounted or
         * holds the token at {@code top - 8}.
         */
        long frozenToken;
        /**
         * Set (under the lock of the allocator) when the slot is released. A plain field rather
         * than an {@link AtomicBoolean}: one object less per continuation.
         */
        private volatile boolean released;

        Slot(ContinuationShadowStackAllocator allocator, Chunk chunk, int index, long top) {
            this.allocator = allocator;
            this.chunk = chunk;
            this.index = index;
            this.top = top;
        }

        /** The top (end address) of the slot. */
        @Uninterruptible(reason = Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public long getTop() {
            return top;
        }

        /** The lowest address of the slot. */
        @Uninterruptible(reason = Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public long getBottom() {
            return top - allocator.slotSize;
        }

        /** The allocator that this slot belongs to. */
        public ContinuationShadowStackAllocator getAllocator() {
            return allocator;
        }

        /** The address of the token of a free (empty) slot. */
        @Uninterruptible(reason = Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public long getFreeToken() {
            return top - 8;
        }

        public long getFrozenToken() {
            return frozenToken;
        }

        public void setFrozenToken(long token) {
            assert token == 0 || (token >= getBottom() && token < top) : "token outside of the slot";
            this.frozenToken = token;
        }

        public boolean isReleased() {
            return released;
        }

        /** Cleanup action: releases the slot of an unreachable continuation. */
        @Override
        public void run() {
            allocator.release(this);
        }
    }

    static final class Chunk {
        final long base;
        final int[] freeSlots;
        int freeCount;
        /**
         * Slots {@code [0, nextUnarmed)} have been armed, and the topmost slot by the kernel. With
         * mapped segments: slots {@code [0, nextUnarmed)} are mapped.
         */
        int nextUnarmed;
        int used;
        /** Position in {@link #available}, or -1. */
        int availableIndex = -1;
        boolean unmapped;
        /** No more slots are armed (minting or mapping failed). */
        boolean closed;

        Chunk(long base, int slots) {
            this.base = base;
            this.freeSlots = new int[slots];
        }
    }

    private final Backend backend;
    private final long chunkSize;
    private final int slotSize;
    private final int slotsPerChunk;
    private final int mintBatch;
    private final long scratchGap;
    private final Budget budget;
    private final int keepEmptyChunks;
    private final boolean mappedSegments;
    /** Slots {@code [0, armLimit)} of a chunk can be armed (the topmost one is armed by the kernel). */
    private final int armLimit;

    private final AtomicBoolean lock = new AtomicBoolean();
    private final ArrayList<Chunk> chunks = new ArrayList<>();
    /** Chunks with free or unarmed slots. Allocation takes from the end. */
    private final ArrayList<Chunk> available = new ArrayList<>();
    private int emptyChunks;
    private long usedSlots;
    private long peakUsedSlots;
    private int peakChunks;
    private long mintedTokens;
    private long mintCalls;
    private long mapFailures;
    private long rearmed;
    private final long[] mintTops;

    /** Slots of {@code slotSize} bytes in chunks of {@link #CHUNK_SIZE}, own budget. */
    public ContinuationShadowStackAllocator(Backend backend, int slotSize, int maxChunks, int keepEmptyChunks) {
        this(backend, CHUNK_SIZE, slotSize, MINT_BATCH, new Budget(maxChunks), keepEmptyChunks);
    }

    /**
     * Slots of {@code slotSize} bytes in chunks of {@code chunkSize} bytes (both powers of two),
     * minted {@code mintBatch} at a time. With {@code mintBatch == 0}, a chunk holds a single slot
     * (a dedicated mapping, whose token the kernel creates).
     */
    public ContinuationShadowStackAllocator(Backend backend, long chunkSize, int slotSize, int mintBatch, Budget budget, int keepEmptyChunks) {
        this(backend, chunkSize, slotSize, mintBatch, budget, keepEmptyChunks, false);
    }

    /**
     * Like {@link #ContinuationShadowStackAllocator(Backend, long, int, int, Budget, int)}; with
     * {@code mappedSegments}, each slot is its own mapping (see the class comment), mapped
     * {@code mintBatch} at a time, and {@code slotSize} must be a multiple of {@link #PAGE_SIZE}.
     */
    public ContinuationShadowStackAllocator(Backend backend, long chunkSize, int slotSize, int mintBatch, Budget budget, int keepEmptyChunks, boolean mappedSegments) {
        if (mappedSegments && (slotSize < PAGE_SIZE || mintBatch <= 0)) {
            throw new IllegalArgumentException("Mapped segments must be at least a page, and mapped at least one at a time");
        }
        if (Long.bitCount(chunkSize) != 1 || chunkSize < PAGE_SIZE || Integer.bitCount(slotSize) != 1 || slotSize < 512 ||
                        !(slotSize <= chunkSize / 2 || (slotSize == chunkSize && mintBatch == 0)) || mintBatch < 0 || (mintBatch == 0 && slotSize != chunkSize)) {
            throw new IllegalArgumentException("The slot size must be a power of two between 512 bytes and half of a chunk, or a whole chunk without minting");
        }
        this.backend = backend;
        this.chunkSize = chunkSize;
        this.slotSize = slotSize;
        this.slotsPerChunk = (int) (chunkSize / slotSize);
        this.mintBatch = mintBatch;
        this.scratchGap = (mintBatch + 1) * PAGE_SIZE;
        this.mintTops = new long[Math.max(1, mintBatch)];
        this.budget = budget;
        this.keepEmptyChunks = keepEmptyChunks;
        this.mappedSegments = mappedSegments;
        this.armLimit = mappedSegments ? slotsPerChunk : slotsPerChunk - 1;
    }

    /** Whether each slot is its own mapping (see the class comment). */
    public boolean isMappedSegments() {
        return mappedSegments;
    }

    public long getChunkSize() {
        return chunkSize;
    }

    public int getSlotSize() {
        return slotSize;
    }

    /**
     * Allocates a free slot, or returns {@code null} if none is available and no chunk can be
     * mapped. The slot holds its token at {@link Slot#getFreeToken()}.
     */
    public Slot allocate() {
        lock();
        try {
            Chunk chunk = null;
            int index = -1;
            while (index < 0) {
                chunk = available.isEmpty() ? mapChunk() : available.get(available.size() - 1);
                if (chunk == null) {
                    return null;
                }
                if (chunk.freeCount == 0) {
                    armBatch(chunk);
                }
                if (chunk.freeCount > 0) {
                    index = chunk.freeSlots[--chunk.freeCount];
                }
                updateAvailable(chunk);
            }
            if (chunk.used == 0) {
                emptyChunks--;
            }
            chunk.used++;
            usedSlots++;
            peakUsedSlots = Math.max(peakUsedSlots, usedSlots);
            Slot slot = new Slot(this, chunk, index, slotTop(chunk, index));
            long token = backend.readWord(slot.getFreeToken());
            if (token != (slot.getTop() | 1)) {
                throw new IllegalStateException("Continuation shadow stack slot without a valid token");
            }
            return slot;
        } finally {
            unlock();
        }
    }

    /**
     * Returns the slot of a continuation that completed or became unreachable. A slot that was
     * left frozen ({@link Slot#getFrozenToken()} non-zero) is rearmed first. Releasing a slot more
     * than once has no effect.
     */
    public void release(Slot slot) {
        lock();
        try {
            if (slot.released) {
                return;
            }
            slot.released = true;
            if (slot.frozenToken != 0) {
                /* Rare (an abandoned frozen continuation): rearming under the lock is fine. */
                backend.rearm(slot.frozenToken, slot.top);
                slot.frozenToken = 0;
                rearmed++;
            }
            if ((mappedSegments || mintBatch == 0) && slotSize > PAGE_SIZE) {
                /*
                 * Pages below the top page (with the token) may have been used deep: free them. Not
                 * for minted slots, whose chunk pages hold the tokens of other slots.
                 */
                backend.discard(slot.top - slotSize, slotSize - PAGE_SIZE);
            }
            Chunk chunk = slot.chunk;
            assert !chunk.unmapped && chunk.used > 0;
            chunk.freeSlots[chunk.freeCount++] = slot.index;
            chunk.used--;
            usedSlots--;
            if (chunk.used == 0) {
                emptyChunks++;
                if (emptyChunks > keepEmptyChunks) {
                    unmapChunk(chunk);
                    return;
                }
            }
            updateAvailable(chunk);
        } finally {
            unlock();
        }
    }

    private long slotTop(Chunk chunk, int index) {
        return chunk.base + (long) (index + 1) * slotSize;
    }

    private Chunk mapChunk() {
        if (!budget.tryAcquire()) {
            return null;
        }
        long base = mappedSegments ? backend.mapFirstSegment(chunkSize, slotSize, chunkSize) : backend.mapChunk(chunkSize, scratchGap, chunkSize);
        if (base <= 0) {
            budget.release();
            mapFailures++;
            return null;
        }
        Chunk chunk = new Chunk(base, slotsPerChunk);
        if (mappedSegments) {
            /* The lowest slot is mapped, with its token. */
            chunk.freeSlots[chunk.freeCount++] = 0;
            chunk.nextUnarmed = 1;
        } else {
            /* The kernel created the token of the topmost slot. */
            chunk.freeSlots[chunk.freeCount++] = slotsPerChunk - 1;
        }
        chunks.add(chunk);
        peakChunks = Math.max(peakChunks, chunks.size());
        emptyChunks++;
        updateAvailable(chunk);
        return chunk;
    }

    private void unmapChunk(Chunk chunk) {
        assert chunk.used == 0;
        removeAvailable(chunk);
        chunks.remove(chunk);
        emptyChunks--;
        chunk.unmapped = true;
        /* Mapped segments: only the slots that were mapped (one VMA, the mappings merged). */
        backend.unmapChunk(chunk.base, mappedSegments ? (long) chunk.nextUnarmed * slotSize : chunkSize);
        budget.release();
    }

    /** Mints tokens for (or maps) the next unarmed slots of the chunk, bottom-up. */
    private void armBatch(Chunk chunk) {
        int count = Math.min(mintBatch, armLimit - chunk.nextUnarmed);
        if (count <= 0 || chunk.closed) {
            return;
        }
        if (mappedSegments) {
            mintCalls++;
            int mapped = backend.mapSegments(slotTop(chunk, chunk.nextUnarmed) - slotSize, slotSize, count);
            for (int i = Math.max(mapped, 0) - 1; i >= 0; i--) {
                chunk.freeSlots[chunk.freeCount++] = chunk.nextUnarmed + i;
            }
            chunk.nextUnarmed += Math.max(mapped, 0);
            mintedTokens += Math.max(mapped, 0);
            if (mapped < count) {
                /* The address space above is taken: the chunk ends here. */
                chunkClosed(chunk);
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            mintTops[i] = slotTop(chunk, chunk.nextUnarmed + i);
        }
        mintCalls++;
        int minted = backend.mint(chunk.base, mintTops, count);
        if (minted <= 0) {
            /* Do not try this chunk again; its free slots remain usable. */
            chunkClosed(chunk);
            return;
        }
        /* Push in reverse order so that the lowest slot is allocated first. */
        for (int i = minted - 1; i >= 0; i--) {
            chunk.freeSlots[chunk.freeCount++] = chunk.nextUnarmed + i;
        }
        chunk.nextUnarmed += minted;
        mintedTokens += minted;
    }

    /** No more slots of the chunk will be armed. */
    private void chunkClosed(Chunk chunk) {
        chunk.closed = true;
    }

    private void updateAvailable(Chunk chunk) {
        boolean shouldBeAvailable = !chunk.unmapped && (chunk.freeCount > 0 || (!chunk.closed && chunk.nextUnarmed < armLimit));
        if (shouldBeAvailable && chunk.availableIndex < 0) {
            chunk.availableIndex = available.size();
            available.add(chunk);
        } else if (!shouldBeAvailable && chunk.availableIndex >= 0) {
            removeAvailable(chunk);
        }
    }

    private void removeAvailable(Chunk chunk) {
        int index = chunk.availableIndex;
        if (index < 0) {
            return;
        }
        Chunk last = available.remove(available.size() - 1);
        if (last != chunk) {
            available.set(index, last);
            last.availableIndex = index;
        }
        chunk.availableIndex = -1;
    }

    private void lock() {
        while (!lock.compareAndSet(false, true)) {
            Thread.onSpinWait();
        }
    }

    private void unlock() {
        lock.set(false);
    }

    /** Number of mapped chunks. */
    public int getChunkCount() {
        lock();
        try {
            return chunks.size();
        } finally {
            unlock();
        }
    }

    /** The maximum number of chunks. */
    public int getMaxChunks() {
        return budget.getMax();
    }

    /** The budget of mappings, which may be shared with other allocators. */
    public Budget getBudget() {
        return budget;
    }

    public long getUsedSlots() {
        return usedSlots;
    }

    /** The highest number of slots in use at the same time. */
    public long getPeakUsedSlots() {
        return peakUsedSlots;
    }

    /** The highest number of chunks mapped at the same time. */
    public int getPeakChunks() {
        return peakChunks;
    }

    public long getMintedTokens() {
        return mintedTokens;
    }

    public long getMintCalls() {
        return mintCalls;
    }

    public long getMapFailures() {
        return mapFailures;
    }

    public long getRearmed() {
        return rearmed;
    }
}
