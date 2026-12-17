package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import org.json.*;

/** Thin Android persistence/transport adapter, independent of departure-card configuration. */
final class CalendarChangeEventPublisher {
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("calendar_changes", Context.MODE_PRIVATE); }
    private static JSONObject load(Context c) throws Exception { return new JSONObject(prefs(c).getString("state", "{}")); }
    private static void save(Context c, JSONObject state) {
        if (!prefs(c).edit().putString("state", state.toString()).commit()) throw new IllegalStateException("CALENDAR_CHANGE_STATE_WRITE_FAILED");
    }

    static synchronized JSONObject status(Context c) throws Exception {
        JSONObject state = load(c);
        JSONArray pending = state.optJSONArray("pending"), snapshot = state.optJSONArray("snapshot");
        state.remove("pending"); state.remove("snapshot");
        return state.put("pendingCount", pending == null ? 0 : pending.length()).put("trackedCount", snapshot == null ? 0 : snapshot.length());
    }

    /** Returns whether the observer job should retry. Persist before publishing or acknowledging. */
    static synchronized boolean scan(Context c, String reason) {
        try {
            JSONObject state = load(c);
            // Retry committed observations before taking another snapshot.
            flush(c, state);
            long now = System.currentTimeMillis();
            state = CalendarChangeEvents.advance(state, DepartureCoordinator.read(c, now), now)
                    .put("reason", reason).put("error", "");
            save(c, state);
            Log.i("TakuCalendarChanges", "scan reason=" + reason + " observedAt=" + now + " changes=" + state.optInt("changeCount"));
            flush(c, state);
            return false;
        } catch (Exception failure) {
            Log.w("TakuCalendarChanges", "Calendar delta scan failed", failure);
            try { save(c, load(c).put("error", "CALENDAR_CHANGE_PUBLISH_OR_SCAN_FAILED")); } catch (Exception ignored) { }
            return true;
        }
    }

    private static void flush(Context c, JSONObject state) throws Exception {
        JSONArray pending = state.optJSONArray("pending");
        while (pending != null && pending.length() > 0) {
            JSONObject message = pending.getJSONObject(0);
            JSONObject receipt = NativeClient.exchange(message, 10_000);
            Log.i("TakuCalendarChanges", "published kind=" + message.getString("matchKey")
                    + " event=" + message.getJSONObject("payload").getLong("eventId"));
            pending.remove(0);
            state.put("lastPublishedAt", System.currentTimeMillis()).put("lastReceipt", receipt).put("error", "");
            save(c, state);
        }
    }
}
