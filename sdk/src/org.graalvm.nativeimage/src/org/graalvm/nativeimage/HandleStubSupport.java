/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.graalvm.nativeimage;

/**
 * Native handles whose reference count the garbage collector reads.
 *
 * A <em>stub</em> is a block of native memory, allocated and owned by the embedder, that stands for
 * a movable Java object (its <em>referent</em>). An embedder creates one or more registries, each
 * with the offsets of three words in its stubs:
 * <ul>
 * <li>the <em>count</em> word: a reference count that native code changes without telling Java;
 * while it is above the registry's {@code noNativeReferences} value, the referent is a root of the
 * collector, unless one of the registry's {@code rootSuppressMask} bits is set in the flags
 * word;</li>
 * <li>the <em>handle</em> word: the referent's current address OR'ed with {@link #MARK_BIT}, so it
 * is negative for every stub bound here. The collector rewrites it when the referent moves. When
 * the referent dies, the collector writes {@link #MARK_BIT} alone into it and puts the stub on the
 * registry's dead list;</li>
 * <li>the <em>flags</em> word: its bits {@link #EMBEDDER_FLAGS} belong to the embedder, which
 * changes them through {@link #setFlags}. Native code on the owner thread (see
 * {@link #nativeOwnerAddress}) may also clear embedder bits in place, as it changes counts: while
 * it runs, every stub of the registry is a root, so no referent dies and the collector writes no
 * flags word. The other bits are zero while the referent lives. Once the referent died, the
 * collector uses them to link the dead list.</li>
 * </ul>
 *
 * The collector never frees, reuses or initializes a stub, never runs code of the embedder, and
 * never allocates while it collects. The embedder takes the dead list with {@link #takeDead} and
 * decides when a stub's memory can be reused.
 *
 * Thread safety: the operations on one registry must not run concurrently with each other
 * (GraalPy: they run under the context's global interpreter lock). Every operation is atomic with
 * respect to the collector. Creating and destroying registries is thread safe.
 *
 * Native code may change counts only on the thread named in the registry's owner word (see
 * {@link #nativeOwnerAddress}). A collection reads the counts one after the other; if that thread
 * runs native code during the collection, the collector could miss a reference that native code
 * moves from one stub to another, so it then treats every stub of the registry as a root.
 */
public interface HandleStubSupport {
    /** Set in the handle word of every stub bound to a registry, also after the referent died. */
    long MARK_BIT = 1L << 63;
    /** The bits of the handle word that hold the referent's address. */
    long ADDRESS_MASK = ~(MARK_BIT | 7L);
    /** The bits of the flags word that belong to the embedder. */
    long EMBEDDER_FLAGS = 7L;

    /**
     * Creates a registry. Offsets are relative to the stub address that is passed to
     * {@link #bind}. Returns 0 if out of memory.
     */
    long createRegistry(long countOffset, long handleOffset, long flagsOffset, long rootSuppressMask, long noNativeReferences);

    /**
     * Removes a registry: the collector no longer reads or updates its stubs, and every stub still
     * registered gets {@link #MARK_BIT} alone in its handle word (it reads as dead). A stub bound to
     * an object that is never reclaimed (image heap, metaspace) is not registered and keeps its
     * address, which stays valid. Stubs and the dead list stay with the embedder.
     */
    void destroyRegistry(long registry);

    /**
     * The number of stubs {@link #destroyRegistry(long, long[], Object[])} hands back: the
     * registered stubs and those on the dead list. Only {@link #bind} and {@link #takeDead} change
     * it; a collection moves stubs from one group to the other.
     */
    long stubCount(long registry);

    /**
     * Removes a registry as {@link #destroyRegistry(long)} does and hands the embedder all of its
     * stubs in the same step, so that no referent dies unseen in between. Writes every registered
     * stub whose referent lives into {@code stubs} and the referent into {@code referents} at the
     * same index, then every stub of the dead list with a null referent, and returns how many it
     * wrote. Afterwards every written stub has {@link #MARK_BIT} alone in its handle word and no
     * bits outside {@link #EMBEDDER_FLAGS} in its flags word. Returns -1, and changes nothing, if
     * an array is shorter than {@link #stubCount}.
     */
    int destroyRegistry(long registry, long[] stubs, Object[] referents);

    /**
     * Writes {@code obj}'s address into the stub's handle word and registers the stub, unless
     * {@code obj} is never reclaimed (image heap, metaspace): such a stub is not registered, its
     * count and flags are never read, and its handle word keeps the address, which stays valid. The
     * stub's flags word must have no bits outside {@link #EMBEDDER_FLAGS}. Returns false, and
     * changes nothing, if out of memory.
     */
    boolean bind(long registry, long stub, Object obj);

    /** The referent of a bound stub, or null if it died. */
    Object get(long registry, long stub);

    /**
     * Sets the bits {@code mask} of a stub's flags word to {@code value} (both within
     * {@link #EMBEDDER_FLAGS}), unless the referent died. Returns false if it died.
     */
    boolean setFlags(long registry, long stub, long mask, long value);

    /**
     * Detaches the dead list and returns its first stub, or 0 if it is empty. The next stub is
     * {@link #nextDead}. The collector does not touch detached stubs again.
     */
    long takeDead(long registry);

    /** The stub after {@code stub} in a list returned by {@link #takeDead}, or 0. */
    long nextDead(long registry, long stub);

    /** Address of a native word that is non-zero while the dead list is not empty. */
    long deadCountAddress(long registry);

    /**
     * Address of the registry's owner word: the {@code IsolateThread} on which native code may
     * change the counts of its stubs (GraalPy: the thread holding the context's global interpreter
     * lock), or 0 if none. The embedder writes it only from Java code, on the thread that becomes or
     * stops being the owner, so that it cannot change during a collection. It starts as 0.
     */
    long nativeOwnerAddress(long registry);
}
