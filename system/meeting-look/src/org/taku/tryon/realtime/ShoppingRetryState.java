// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/**
 * Main-thread-only lease for an explicit retry of the same failed shopping item.
 * It owns no media or transport. Callers must scope cleanup callbacks to the
 * originating session and discard the retained item when this lease expires.
 */
final class ShoppingRetryState {
    static final long TTL_MS = 120_000L;
    private enum Phase { EMPTY, WAITING, TAKEN }
    private Phase phase = Phase.EMPTY;
    private long expiresAt, latestTime;
    private boolean restored, restoreRejected, cameraClosed, clockExpired;

    /** A duplicate failure cannot extend the lease or rearm an expired item. */
    boolean failed(long now) {
        if (phase != Phase.EMPTY) {
            if (phase == Phase.WAITING) observe(now);
            return false;
        }
        if (now < 0 || now > Long.MAX_VALUE - TTL_MS) return false;
        latestTime = now; expiresAt = now + TTL_MS;
        phase = Phase.WAITING;
        return true;
    }

    /** Cancellation, disposal, or a genuinely new user-started session. */
    void clear() {
        phase = Phase.EMPTY; expiresAt = latestTime = 0;
        restored = restoreRejected = cameraClosed = clockExpired = false;
    }

    boolean waiting() { return phase == Phase.WAITING; }

    /** An unconfirmed restoration is terminal for this lease. */
    void bridgeRestored(boolean confirmed) {
        if (phase != Phase.WAITING) return;
        if (!confirmed) restoreRejected = true;
        restored = confirmed && !restoreRejected;
    }

    void cameraClosed() {
        if (phase == Phase.WAITING) cameraClosed = true;
    }

    boolean ready(long now) {
        return remainingMs(now) > 0 && restored && !restoreRejected && cameraClosed;
    }

    /** Only the Retry button may consume this lease; reads and cleanup never do. */
    boolean take(long now) {
        if (!ready(now)) return false;
        phase = Phase.TAKEN;
        return true;
    }

    boolean expired(long now) {
        if (phase != Phase.WAITING) return false;
        observe(now);
        return clockExpired;
    }

    long remainingMs(long now) {
        if (phase != Phase.WAITING) return 0;
        observe(now);
        return clockExpired ? 0 : expiresAt - now;
    }

    private void observe(long now) {
        if (now < 0 || now < latestTime || now >= expiresAt) clockExpired = true;
        if (now > latestTime) latestTime = now;
    }
}
