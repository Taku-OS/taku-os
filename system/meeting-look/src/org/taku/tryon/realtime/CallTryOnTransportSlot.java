// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Late prepared transports are closed instead of being published after an independent deadline. */
final class CallTryOnTransportSlot<T> {
    interface Closer<T> { void close(T value); }
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<T> value = new AtomicReference<>();
    private final Closer<T> closer;
    CallTryOnTransportSlot(Closer<T> closer) { this.closer = closer; }
    boolean attach(T next) {
        if (closed.get()) { closer.close(next); return false; }
        if (!value.compareAndSet(null, next)) { closer.close(next); return false; }
        if (closed.get()) { drop(); return false; }
        return true;
    }
    T get() { return closed.get() ? null : value.get(); }
    void close() { closed.set(true); drop(); }
    private void drop() { T owned = value.getAndSet(null); if (owned != null) closer.close(owned); }
}
