// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** A camera callback from this exact opening must precede any model request. */
final class MeetingLookCameraGate {
    private long generation, deadline;
    private boolean waiting, ready, consumed;
    long begin(long now) { generation++; deadline = now + 8_000; waiting = true; ready = consumed = false; return generation; }
    boolean ready(long ticket, long now) {
        if (ticket != generation || !waiting || consumed || now > deadline) return false;
        ready = true; return true;
    }
    boolean admit(long ticket, long now, boolean visible, boolean cameraOpen) {
        if (ticket != generation || !waiting || !ready || consumed || now > deadline || !visible || !cameraOpen) return false;
        consumed = true; waiting = false; return true;
    }
    boolean waiting(long ticket) { return ticket == generation && waiting && !consumed; }
    void close() { generation++; waiting = ready = consumed = false; }
}
