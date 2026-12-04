package org.agentos.lab;

import java.io.IOException;
import java.util.function.LongSupplier;
import org.json.JSONObject;

import static org.agentos.lab.PhoneGestureSession.integer;

/** One continuous pointer stream, including release on interrupted delivery. */
record PhoneSwipe(int fromX, int fromY, int toX, int toY, int durationMs) {
    static final int MIN_DURATION_MS = 100;

    static PhoneSwipe parse(JSONObject args) throws Exception {
        PhoneSwipe swipe = new PhoneSwipe(integer(args, "fromX"), integer(args, "fromY"),
                integer(args, "toX"), integer(args, "toY"), integer(args, "durationMs"));
        PhoneGestureSession.coordinates(swipe.fromX, swipe.fromY);
        PhoneGestureSession.coordinates(swipe.toX, swipe.toY);
        if (swipe.durationMs < MIN_DURATION_MS || swipe.durationMs > 5000)
            throw new IOException("Swipe duration must be between 100 and 5000 milliseconds");
        return swipe;
    }

    void dispatch(PhoneGestureSession pointer, String owner, int display, LongSupplier clock,
            PhoneActionObservation observation) throws Exception {
        PhoneSubgoalDeadline deadline = observation == null ? null : observation.deadline();
        if (observation != null) {
            pointer.requireIdle();
            observation.beforeInput();
            if (deadline != null) deadline.check();
            observation.requireSwipeGrant();
        }
        pointer.touch(owner, display, "DOWN", fromX, fromY);
        try {
            long start = clock.getAsLong();
            while (true) {
                if (deadline != null) deadline.check();
                if (observation != null) observation.requireSwipeGrant();
                float fraction = Math.min(1f, (float) (clock.getAsLong() - start) / durationMs);
                pointer.touch(owner, display, "MOVE", Math.round(fromX + (toX - fromX) * fraction),
                        Math.round(fromY + (toY - fromY) * fraction));
                if (fraction >= 1f) break;
                Thread.sleep(16);
            }
            if (observation != null) {
                observation.requireControl();
                observation.requireSwipeGrant();
            }
            pointer.touch(owner, display, "UP", toX, toY);
            if (observation != null) observation.dispatched();
        } finally {
            pointer.cancelOwner(owner);
        }
    }
}
