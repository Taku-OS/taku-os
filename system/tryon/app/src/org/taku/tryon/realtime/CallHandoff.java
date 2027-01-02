// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** A single preview's handoff. No timeouts, retries or provider actions may authorize output. */
final class CallHandoff {
    enum Phase { PRIVATE, RELEASING_CAMERA, CONNECTING, WAITING_FOR_VIDEO, APPLIED, STOPPING, RESTORED, RESTORE_FAILED }
    private Phase phase = Phase.PRIVATE;
    synchronized Phase phase() { return phase; }
    synchronized boolean apply(boolean meeting, boolean result, boolean unlocked, boolean running) {
        if (!meeting || !result || !unlocked || !running || phase != Phase.PRIVATE) return false;
        phase = Phase.RELEASING_CAMERA;
        return true;
    }
    synchronized boolean cameraClosed() {
        if (phase != Phase.RELEASING_CAMERA) return false;
        phase = Phase.CONNECTING;
        return true;
    }
    synchronized boolean connected() {
        if (phase != Phase.CONNECTING) return false;
        phase = Phase.WAITING_FOR_VIDEO;
        return true;
    }
    synchronized boolean delivered() {
        if (phase != Phase.WAITING_FOR_VIDEO) return false;
        phase = Phase.APPLIED;
        return true;
    }
    synchronized void stop() {
        if (phase != Phase.RESTORED && phase != Phase.RESTORE_FAILED) phase = Phase.STOPPING;
    }
    synchronized void restored(boolean ok) {
        if (phase == Phase.STOPPING) phase = ok ? Phase.RESTORED : Phase.RESTORE_FAILED;
    }
}
