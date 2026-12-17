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
package org.graalvm.wasm.predefined.wasi;

import static org.graalvm.wasm.predefined.wasi.WasiClockTimeGetNode.monotonicNow;
import static org.graalvm.wasm.predefined.wasi.WasiClockTimeGetNode.realtimeNow;

import java.util.concurrent.TimeUnit;

import org.graalvm.wasm.WasmArguments;
import org.graalvm.wasm.WasmInstance;
import org.graalvm.wasm.WasmLanguage;
import org.graalvm.wasm.WasmModule;
import org.graalvm.wasm.WasmStore;
import org.graalvm.wasm.memory.WasmMemory;
import org.graalvm.wasm.predefined.WasmBuiltinRootNode;
import org.graalvm.wasm.predefined.wasi.fd.Fd;
import org.graalvm.wasm.predefined.wasi.types.Clockid;
import org.graalvm.wasm.predefined.wasi.types.Errno;
import org.graalvm.wasm.predefined.wasi.types.Event;
import org.graalvm.wasm.predefined.wasi.types.EventFdReadwrite;
import org.graalvm.wasm.predefined.wasi.types.Eventtype;
import org.graalvm.wasm.predefined.wasi.types.Subclockflags;
import org.graalvm.wasm.predefined.wasi.types.Subscription;
import org.graalvm.wasm.predefined.wasi.types.SubscriptionU;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleSafepoint;
import com.oracle.truffle.api.frame.VirtualFrame;

public final class WasiPollOneoffNode extends WasmBuiltinRootNode {

    private static final int SUBSCRIPTION_DATA = Long.BYTES + SubscriptionU.CONTENTSOFFSET;
    private static final int EVENT_DATA = Event.BYTES - EventFdReadwrite.BYTES;
    private static final int ABSTIME = FlagUtils.flagsShort(Subclockflags.SubscriptionClockAbstime);

    public WasiPollOneoffNode(WasmLanguage language, WasmModule module) {
        super(language, module);
    }

    @Override
    public Object executeWithInstance(VirtualFrame frame, WasmInstance instance) {
        Object[] args = frame.getArguments();
        return poll(instance.store(), memory(frame),
                        Integer.toUnsignedLong((int) WasmArguments.getArgument(args, 0)),
                        Integer.toUnsignedLong((int) WasmArguments.getArgument(args, 1)),
                        (int) WasmArguments.getArgument(args, 2),
                        Integer.toUnsignedLong((int) WasmArguments.getArgument(args, 3)));
    }

    @TruffleBoundary
    private int poll(WasmStore store, WasmMemory memory, long input, long output, int count, long result) {
        if (count == 0) {
            return Errno.Inval.ordinal();
        }
        // Keep addresses unsigned even when a subscription crosses the 2 GiB boundary.
        long size = Math.min(memoryLib.byteSize(memory), 1L << 32);
        long inputEnd = input + Integer.toUnsignedLong(count) * Subscription.BYTES;
        long outputEnd = output + Integer.toUnsignedLong(count) * Event.BYTES;
        if (inputEnd > size || outputEnd > size || result + Integer.BYTES > size) {
            return Errno.Fault.ordinal();
        }
        // Events are smaller than subscriptions, so an in-place poll can compact its input.
        // Reject offset overlap that could overwrite a subscription before we read it.
        if (output > input && output < inputEnd) {
            return Errno.Inval.ordinal();
        }

        long start = monotonicNow();
        long now = start;
        for (;;) {
            long waitNanos = Long.MAX_VALUE;
            int ready = 0;
            for (int i = 0; i < count; i++) {
                if ((i & 1023) == 0) {
                    TruffleSafepoint.poll(this);
                }
                long sub = input + (long) i * Subscription.BYTES;
                int type = memoryLib.load_i32_8u(memory, this, sub + Long.BYTES);
                long data = sub + SUBSCRIPTION_DATA;
                Errno error = Errno.Success;
                long nbytes = 0;
                if (type == Eventtype.Clock.toValue()) {
                    int id = memoryLib.load_i32(memory, this, data);
                    int flags = memoryLib.load_i32_16u(memory, this, data + 24);
                    if ((flags & ~ABSTIME) != 0 || id < 0 || id > Clockid.ThreadCputimeId.toValue()) {
                        return Errno.Inval.ordinal();
                    }
                    if (id == Clockid.Monotonic.toValue() || id == Clockid.Realtime.toValue()) {
                        long timeout = memoryLib.load_i64(memory, this, data + 8);
                        long remaining = remainingNanos(id, flags, timeout, start, now);
                        if (remaining > 0) {
                            waitNanos = Math.min(waitNanos, remaining);
                            continue;
                        }
                    } else {
                        error = Errno.Notsup;
                    }
                } else if (type == Eventtype.FdRead.toValue() || type == Eventtype.FdWrite.toValue()) {
                    Fd fd = store.fdManager().get(memoryLib.load_i32(memory, this, data));
                    if (fd == null) {
                        error = Errno.Badf;
                    } else {
                        Fd.PollResult status = fd.poll(type == Eventtype.FdRead.toValue());
                        error = status.error();
                        nbytes = status.nbytes();
                    }
                } else {
                    return Errno.Inval.ordinal();
                }
                long event = output + (long) ready * Event.BYTES;
                memoryLib.store_i64(memory, this, event, memoryLib.load_i64(memory, this, sub));
                memoryLib.store_i32_16(memory, this, event + 8, error.toValue());
                memoryLib.store_i32_8(memory, this, event + 10, (byte) type);
                memoryLib.store_i64(memory, this, event + EVENT_DATA, nbytes);
                memoryLib.store_i32_16(memory, this, event + EVENT_DATA + 8, (short) 0);
                ready++;
            }
            if (ready > 0) {
                memoryLib.store_i32(memory, this, result, ready);
                return Errno.Success.ordinal();
            }
            // Recompute the remaining interval if a safepoint temporarily interrupts the sleep.
            TruffleSafepoint.setBlockedThreadInterruptible(this, deadline -> TimeUnit.NANOSECONDS.sleep(deadline - monotonicNow()), now + waitNanos);
            now = monotonicNow();
        }
    }

    private static long remainingNanos(int id, int flags, long timeout, long start, long now) {
        // Relative sleeps measure elapsed time even if the wall clock changes.
        long clock = now - start;
        if (flags == ABSTIME) {
            clock = id == Clockid.Realtime.toValue() ? realtimeNow() : now;
        }
        if (Long.compareUnsigned(timeout, clock) <= 0) {
            return 0;
        }
        // WASI timestamps are unsigned. Split a wait that exceeds Java's signed duration range.
        long remaining = timeout - clock;
        return remaining < 0 ? Long.MAX_VALUE : remaining;
    }

    @Override
    public String builtinNodeName() {
        return "__wasi_poll_oneoff";
    }
}
