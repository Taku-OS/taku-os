// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** One run's explicit look confirmation; no Android, pixels, credentials or persistence. */
final class ZoomOutfitPrejoinState {
    static final long RESULT_FRAME_MAX_AGE_MS = 2_000L;
    private final long generation;
    private boolean active = true, ready, dirty, confirmed, handingOff;
    private long receivedSequence, receivedAt, deliveredSequence, deliveredAt;

    ZoomOutfitPrejoinState(long generation) { this.generation = generation; }

    synchronized long generation() { return generation; }

    /** Bridge acceptance alone is not evidence that the result card decoded and displayed the image. */
    synchronized boolean acceptedFrame(long candidate, long sequence, long at) {
        if (!matches(candidate) || dirty || handingOff || sequence <= receivedSequence || at < 0) return false;
        receivedSequence = sequence; receivedAt = at; return true;
    }

    /** Reserve only the current genuine receipt for the visible renderer, without making it ready. */
    synchronized boolean acquireFrame(long candidate, long sequence, long at, long now) {
        if (!matches(candidate) || dirty || handingOff || sequence < 1 || sequence != receivedSequence
                || at != receivedAt || !freshResult(at, now)) return false;
        deliveredSequence = sequence; deliveredAt = at; return true;
    }

    /** New returns cannot retire an acquired frame while the renderer is decoding/displaying it. */
    synchronized boolean displayedFrame(long candidate, long sequence, long now) {
        if (!matches(candidate) || dirty || handingOff || sequence != deliveredSequence
                || sequence < 1 || !freshResult(deliveredAt, now)) return false;
        deliveredSequence = deliveredAt = 0;
        ready = true; return true;
    }

    static boolean freshResult(long at, long now) {
        return now >= at && now - at <= RESULT_FRAME_MAX_AGE_MS;
    }

    /** A changed draft cannot be reconfirmed by a late frame from the previous look. */
    synchronized void draftChanged(long candidate) {
        if (!matches(candidate) || handingOff) return;
        dirty = true; ready = confirmed = false;
        receivedSequence = receivedAt = deliveredSequence = deliveredAt = 0;
    }

    synchronized boolean ready(long candidate) { return matches(candidate) && ready && !dirty; }

    synchronized boolean confirm(long candidate) {
        if (!ready(candidate) || handingOff) return false;
        confirmed = true; return true;
    }

    synchronized boolean confirmed(long candidate) { return ready(candidate) && confirmed; }

    synchronized boolean mayHandoff(long candidate) { return confirmed(candidate) && !handingOff; }

    synchronized boolean beginHandoff(long candidate) {
        if (!mayHandoff(candidate)) return false;
        handingOff = true; return true;
    }

    synchronized boolean handoffAdmitted(long candidate) {
        return confirmed(candidate) && handingOff;
    }

    synchronized void close(long candidate) {
        if (generation != candidate) return;
        active = ready = confirmed = handingOff = false;
        receivedSequence = receivedAt = deliveredSequence = deliveredAt = 0;
    }

    private boolean matches(long candidate) { return active && generation == candidate; }
}
