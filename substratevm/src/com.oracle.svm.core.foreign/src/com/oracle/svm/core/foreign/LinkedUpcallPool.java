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
package com.oracle.svm.core.foreign;

import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.IsolateListenerSupport.IsolateListener;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/**
 * The executable entries and their writable records belong to the linked image. Each isolate
 * maintains its own strong references to the Java objects used by its entries. Only allocation
 * and release touch the ownership word atomically. An upcall just reads the three words.
 */
public final class LinkedUpcallPool implements IsolateListener {
    public static final String RECORDS = "__svm_ffi_records";
    public static final String OFFSETS = "__svm_ffi_offsets";
    public static final int RECORD_SIZE = 3 * Long.BYTES;

    private static final CGlobalData<Pointer> DATA = CGlobalDataFactory.forSymbol(RECORDS);
    private static final CGlobalData<Pointer> TABLE = CGlobalDataFactory.forSymbol(OFFSETS);
    private static final int ARGUMENT = Long.BYTES;
    private static final int TARGET = 2 * Long.BYTES;

    private static final class Binding {
        final int index;
        final PinnedObject argument;
        PinnedObject receiver;

        Binding(int index, Object argument) {
            this.index = index;
            this.argument = PinnedObject.create(argument);
        }
    }

    private final Map<Long, Binding> bindings = new HashMap<>();
    private int next;

    @Uninterruptible(reason = Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static Pointer recordAt(int index) {
        return DATA.get().add(index * RECORD_SIZE);
    }

    private static Pointer entryAt(int index) {
        /* Never assume adjacency or order of functions after linking. */
        Pointer table = TABLE.get();
        return table.add(table.readInt(index * Integer.BYTES));
    }

    synchronized Pointer allocate(Object argument, CFunctionPointer stub) {
        int capacity = SubstrateOptions.ForeignUpcallSlots.getValue();
        for (int remaining = capacity; remaining > 0; remaining--) {
            int index = next;
            next = next + 1 == capacity ? 0 : next + 1;
            Pointer record = recordAt(index);
            if (record.logicCompareAndSwapWord(0, Word.zero(), CurrentIsolate.getIsolate(), LocationIdentity.ANY_LOCATION)) {
                Binding binding = null;
                boolean published = false;
                try {
                    Pointer entry = entryAt(index);
                    binding = new Binding(index, argument);
                    record.writeWord(ARGUMENT, binding.argument.addressOfObject());
                    record.writeWord(TARGET, stub);
                    bindings.put(entry.rawValue(), binding);
                    published = true;
                    return entry;
                } finally {
                    if (!published) {
                        release(record);
                        if (binding != null) {
                            binding.argument.close();
                        }
                    }
                }
            }
        }
        throw new OutOfMemoryError("All " + capacity + " linked FFM upcall slots are in use. Close unused arenas or increase -H:ForeignUpcallSlots at image build time.");
    }

    synchronized void specialize(long address, CFunctionPointer stub, Object receiver) {
        Binding binding = bindings.get(address);
        VMError.guarantee(binding != null, "Unknown linked upcall");
        Pointer record = recordAt(binding.index);
        /* The arena has not published the function pointer yet. Retain the original handle too. */
        if (receiver != null) {
            binding.receiver = PinnedObject.create(receiver);
            record.writeWord(ARGUMENT, binding.receiver.addressOfObject());
        }
        record.writeWord(TARGET, stub);
    }

    synchronized void free(long address) {
        Binding binding = bindings.remove(address);
        VMError.guarantee(binding != null, "Unknown linked upcall");
        release(recordAt(binding.index));
        if (binding.receiver != null) {
            binding.receiver.close();
        }
        binding.argument.close();
    }

    @Uninterruptible(reason = Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void release(Pointer record) {
        record.writeWord(TARGET, Word.zero());
        record.writeWord(ARGUMENT, Word.zero());
        /* Publish the free slot only after clearing both pointers into this isolate. */
        boolean owned = record.logicCompareAndSwapWord(0, CurrentIsolate.getIsolate(), Word.zero(), LocationIdentity.ANY_LOCATION);
        VMError.guarantee(owned, "Invalid linked upcall owner");
    }

    @Override
    @Uninterruptible(reason = "The isolate teardown is in progress.")
    public void onIsolateTeardown() {
        /* Global arenas outlive Java shutdown hooks. The owning heap and its pins go away now. */
        for (int i = 0; i < SubstrateOptions.ForeignUpcallSlots.getValue(); i++) {
            Pointer record = recordAt(i);
            if (record.<Pointer>readWord(0).equal(CurrentIsolate.getIsolate())) {
                release(record);
            }
        }
    }
}
