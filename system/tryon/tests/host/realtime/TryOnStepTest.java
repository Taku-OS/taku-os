// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.EnumSet;

public final class TryOnStepTest {
    public static void main(String[] args) {
        EnumSet<TryOnStep> seen = EnumSet.noneOf(TryOnStep.class);
        // Include transient combinations such as a stale image while a session is closing.
        for (int mask = 0; mask < 512; mask++) {
            boolean active = (mask & 1) != 0, busy = (mask & 2) != 0;
            boolean selected = (mask & 4) != 0, loading = (mask & 8) != 0, readable = (mask & 16) != 0;
            boolean key = (mask & 32) != 0, camera = (mask & 64) != 0, overlay = (mask & 128) != 0;
            boolean retry = (mask & 256) != 0;
            TryOnStep step = TryOnStep.next(active, busy, selected, loading, readable, key, camera, overlay, retry);
            seen.add(step);
            boolean idle = !active && !busy;
            boolean image = idle && selected && !loading && readable;
            boolean ready = image && key && camera && overlay;
            boolean valid = switch (step) {
                case ACTIVE -> active && step.button.startsWith("Stop");
                case CLOSING -> !active && busy && step.button.startsWith("Stop");
                case EMPTY -> idle && !selected;
                case LOADING -> idle && selected && loading;
                case REPLACE -> idle && selected && !loading && !readable;
                case KEY -> image && !key;
                case CAMERA -> image && key && !camera;
                case OVERLAY -> image && key && camera && !overlay;
                case START -> ready && !retry && step.button.startsWith("Start");
                case RETRY -> ready && retry && step.button.startsWith("Retry");
            };
            if (!valid || step.button.isBlank()) {
                throw new AssertionError("Unexpected " + step + " for mask " + mask);
            }
        }
        if (seen.size() != TryOnStep.values().length) throw new AssertionError("Reached only " + seen);
        System.out.println("TryOnStepTest: all 512 combinations passed");
    }
}
