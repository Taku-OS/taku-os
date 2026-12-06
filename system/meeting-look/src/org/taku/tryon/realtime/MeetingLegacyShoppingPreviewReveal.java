// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** One real-result reveal per window, fenced permanently by any user presentation choice. */
final class MeetingLegacyShoppingPreviewReveal {
    private boolean claimed, interrupted;
    private long epoch = 1;
    long claim(boolean realResultReady) {
        if (!realResultReady || claimed || interrupted) return 0;
        claimed = true; return epoch;
    }
    void interrupt() { interrupted = true; epoch++; }
    boolean current(long ticket) { return ticket != 0 && ticket == epoch && claimed && !interrupted; }
}
