package org.agentos.lab;

import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/**
 * The life of one wake, from the commit that created it to its end. {@link #move} is the only writer of
 * a wake's `state`, and it only goes forward: a run starts once, its conclusion is stored once, and what
 * ended never comes back.
 */
final class WakeState {
    private static final Map<String, Set<String>> NEXT = Map.of(
            "materializing", Set.of("queued", "proposed", "confirmed", "declined", "revoked"),
            "proposed", Set.of("snoozed", "confirmed", "declined", "revoked", "expired"),
            "snoozed", Set.of("proposed", "confirmed", "declined", "revoked"),
            "queued", Set.of("running", "revoked", "concluded"),
            "confirmed", Set.of("running", "revoked", "concluded"),
            "running", Set.of("stopping", "concluded"),
            "stopping", Set.of("concluded"),
            "concluded", Set.of("finished"));
    /** A proposal the user can see and has not answered. */
    static final Set<String> OPEN = Set.of("proposed", "snoozed");
    /** Waiting for the task queue. */
    static final Set<String> WAITING = Set.of("queued", "confirmed");
    /** The user's word, for this run or its binding, lets it work. */
    static final Set<String> ALLOWED = Set.of("queued", "confirmed", "running");
    /** Its job is in the task queue, or was and has not been settled. */
    static final Set<String> EXECUTING = Set.of("queued", "confirmed", "running", "stopping", "concluded");

    private WakeState() {}

    static boolean unfinished(JSONObject wake) throws Exception { return NEXT.containsKey(wake.getString("state")); }

    /** Made for the user to answer, and not answered: also while its task files are still being written. */
    static boolean undecided(JSONObject wake) throws Exception {
        String state = wake.getString("state");
        return OPEN.contains(state) || state.equals("materializing") && wake.getString("kind").equals("proposal");
    }

    static JSONObject move(JSONObject wake, String to, long now) throws Exception {
        String from = wake.getString("state");
        boolean asks = wake.getString("kind").equals("proposal");
        if (!NEXT.getOrDefault(from, Set.of()).contains(to) || from.equals("materializing") && !to.equals("revoked") && asks == to.equals("queued"))
            throw new IllegalStateException("EVENT_WAKE_STATE: " + from + " to " + to);
        // What belongs to waiting for the user leaves with it.
        wake.remove("noticePending");
        wake.remove("snoozeUntil");
        wake.put("state", to);
        switch (to) {
            case "proposed" -> wake.put("proposedAt", now).put("noticePending", true);
            case "running" -> wake.put("startedAt", now);
            case "confirmed", "finished" -> wake.put("settledAt", now);
            case "declined" -> wake.put("settledAt", now).put("closePending", true);
            // Nobody acted, so nothing else takes its notice down.
            case "expired" -> wake.put("settledAt", now).put("closePending", true).put("noticePending", true);
            case "revoked", "stopping" -> wake.put("settledAt", now).put("revokedAt", now).put("closePending", true);
            default -> { }
        }
        return wake;
    }

    /**
     * A wake stored before runs had states of their own: what it already did is kept, so it is never admitted
     * again. One that expired when only the bus recorded it still has its task record to close.
     */
    static void restore(JSONObject wake) throws Exception {
        if (wake.getString("state").equals("expired") && !wake.has("closedAt")) wake.put("closePending", true);
        if (wake.remove("revocationPending") != null) wake.put("closePending", true);
        Object concluded = wake.remove("concluded");
        if (WAITING.contains(wake.getString("state")) && wake.has("startedAt"))
            wake.put("state", concluded != null ? "concluded" : wake.has("revokedAt") ? "stopping" : "running");
    }
}
