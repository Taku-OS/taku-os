package org.agentos.lab;

import java.util.Set;
import org.json.JSONObject;

/**
 * Broker side of the Take Over overlay heartbeat. Android-free so host tests cover it.
 *
 * <p>The broker refreshes the overlay through {@code /system/bin/content call}, which starts a
 * new JVM each time (about 1.2 s on Pixel 9), after a WMS read and a short pause. The overlay's
 * expiry therefore has to cover several of those rounds; it is not tied to the monitor pause.
 *
 * <p>Only the user's own actions (Take Over, a physical key, locking or turning off the screen,
 * an explicit Stop) permanently end control for an agent turn. Losing the heartbeat or failing
 * to reach the overlay stops the session but lets the same turn observe and start again.
 */
final class ForegroundHeartbeat {
    /** Mirrored by ForegroundControlOverlay.HEARTBEAT_TIMEOUT_MS; host tests keep them equal. */
    static final long OVERLAY_TIMEOUT_MS = 6_000;
    static final long MONITOR_PAUSE_MS = 200;
    /** Overlay reasons sent with foreground/stop and reported in the heartbeat reply. */
    static final String LOST = "HEARTBEAT_LOST";
    static final String USER = "USER_TAKEOVER";
    /** The broker hid its own controls (Stop, failed start, idle cleanup). */
    static final String HIDDEN = "OVERLAY_HIDDEN";
    /** Transport/infrastructure failures: the user did nothing, so nothing is revoked. */
    private static final Set<String> TRANSPORT = Set.of(LOST, HIDDEN, "FOREGROUND_UI_UNAVAILABLE",
            "FOREGROUND_TIMEOUT", "FOREGROUND_COMMAND_FAILED", "FOREGROUND_FRAMEWORK_REQUIRED",
            "FOREGROUND_UNAVAILABLE", "RESULT_LIMIT");

    static boolean revokes(String reason) { return !TRANSPORT.contains(reason); }

    /** Null while the overlay is shown for the owner; otherwise why control ended. */
    static String ended(JSONObject overlay) throws Exception {
        if (overlay.getBoolean("visible")) return null;
        String ended = overlay.optString("ended");
        return LOST.equals(ended) || HIDDEN.equals(ended) ? ended : "TAKEN_OVER";
    }

    /** Audit outcome of a foreground/stop request. Unknown or missing reasons are a user Stop. */
    static String stopOutcome(JSONObject args) {
        String reason = args.optString("reason");
        if (LOST.equals(reason)) return LOST;
        return USER.equals(reason) ? "TAKEN_OVER" : "STOPPED";
    }
}
