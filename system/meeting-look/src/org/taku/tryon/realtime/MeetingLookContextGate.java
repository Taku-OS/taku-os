// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** A missing meeting may be supplied only for the exact still-visible approved look. */
final class MeetingLookContextGate {
    private long ticket, generation;
    private Object selection;
    private boolean pending;

    long begin(Object acceptedSelection, long lookGeneration) {
        if (acceptedSelection == null || lookGeneration <= 0) throw new IllegalArgumentException();
        ticket++; selection = acceptedSelection; generation = lookGeneration; pending = true;
        return ticket;
    }
    boolean current(long expected, Object acceptedSelection, long lookGeneration, boolean ready) {
        return pending && ready && expected == ticket && acceptedSelection == selection
                && lookGeneration == generation;
    }
    boolean consume(long expected, Object acceptedSelection, long lookGeneration, boolean ready) {
        if (!current(expected, acceptedSelection, lookGeneration, ready)) return false;
        cancel(); return true;
    }
    boolean cancel() {
        if (!pending) return false;
        pending = false; ticket++; selection = null; generation = 0; return true;
    }
    boolean pending() { return pending; }
    long ticket() { return ticket; }
}
