// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

/** Process-local, one-shot approval. A service restart cannot create or renew it. */
final class Run {
    enum End { STOP, PAUSE, GAP }
    enum State { OFF, STARTING, RECORDING, MISSING, STOPPING, PAUSED, INTERRUPTED, START_FAILED, WAKE_BUSY, NO_INPUT }

    private State state = State.OFF;
    private int serial;
    private boolean claimed;
    private End reason;
    private State onFailure;

    synchronized void startingFailure(State cause) {
        if (state == State.STARTING) onFailure = cause;
    }

    synchronized int confirm(boolean foreground, boolean consent) {
        if (!foreground || !consent || busy()) return 0;
        state = State.STARTING;
        reason = null;
        onFailure = State.START_FAILED;
        return ++serial;
    }

    synchronized boolean claim(int id) {
        if (state != State.STARTING || claimed || serial != id) return false;
        claimed = true;
        return true;
    }

    synchronized boolean active() {
        return claimed && (state == State.STARTING || state == State.RECORDING || state == State.MISSING);
    }

    synchronized void listening() {
        if (active()) {
            state = State.RECORDING;
            onFailure = State.INTERRUPTED;
        }
    }

    synchronized void missing() {
        if (state == State.RECORDING) state = State.MISSING;
    }

    synchronized void end(End why) {
        if (busy()) {
            state = State.STOPPING;
            if (reason != End.GAP) reason = why;
            if (!claimed) finish();
        } else if (why == End.STOP) {
            state = State.OFF;
        }
    }

    synchronized boolean busy() {
        return state == State.STARTING || state == State.RECORDING || state == State.MISSING || state == State.STOPPING;
    }

    synchronized boolean interrupted() { return reason == End.GAP; }
    synchronized State state() { return state; }

    synchronized void finish() {
        claimed = false;
        state = reason == End.STOP ? State.OFF :
                reason == End.PAUSE ? State.PAUSED : onFailure;
    }
}
