package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

/** Pure, durable calendar delta/outbox policy. Calendar text is opaque data. */
final class CalendarChangeEvents {
    static final int TEXT_CODEPOINTS = 256, MAX_PENDING = 1000, MAX_RECENT = 100;

    static JSONObject advance(JSONObject previous, Collection<CalendarChangeTracker.Event> rows, long now) throws Exception {
        JSONObject next = new JSONObject(previous.toString());
        Map<Long, CalendarChangeTracker.Event> before = new TreeMap<>();
        JSONArray baseline = previous.optJSONArray("snapshot");
        if (baseline != null) for (int i = 0; i < baseline.length(); i++) {
            var event = event(baseline.getJSONObject(i));
            // Passage of time is not cancellation. Do not emit a delete as a meeting starts.
            if (event.start() > now) before.put(event.eventId(), event);
        }
        var current = CalendarChangeTracker.snapshot(rows, now);
        var changes = CalendarChangeTracker.diff(baseline == null ? null : before, current);
        JSONArray pending = next.optJSONArray("pending");
        if (pending == null) pending = new JSONArray();
        if (pending.length() + changes.size() > MAX_PENDING) throw new IllegalStateException("CALENDAR_CHANGE_OUTBOX_FULL");
        JSONArray recent = new JSONArray();
        for (var change : changes) {
            JSONObject message = message(change, previous.optLong("lastScanAt"), now);
            pending.put(message);
            if (recent.length() < MAX_RECENT) recent.put(message.getJSONObject("payload"));
        }
        JSONArray snapshot = new JSONArray();
        for (var event : current.values()) snapshot.put(snapshot(event));
        return next.put("snapshot", snapshot).put("pending", pending).put("changes", recent)
                .put("changeCount", changes.size()).put("lastScanAt", now).put("baselineInitialized", true);
    }

    static JSONObject message(CalendarChangeTracker.Change change, long beforeAt, long observedAt) throws Exception {
        JSONObject payload = new JSONObject().put("kind", change.kind()).put("observedAt", observedAt)
                .put("eventId", (change.after() == null ? change.before() : change.after()).eventId())
                .put("before", bounded(change.before(), beforeAt)).put("after", bounded(change.after(), observedAt));
        // Include the observation epoch: A -> B -> A -> B is a new transition, but replaying
        // a persisted outbox message after a crash has exactly the same identity.
        String identity = new JSONArray().put(change.kind()).put(observedAt)
                .put(identity(change.before())).put(identity(change.after())).toString();
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
        StringBuilder key = new StringBuilder("calendar-change:");
        for (byte b : digest) key.append(String.format(Locale.ROOT, "%02x", b & 255));
        return new JSONObject().put("op", "proactiveEvents").put("action", "publish")
                .put("source", "calendar_change").put("matchKey", change.kind()).put("dedupeKey", key.toString()).put("payload", payload);
    }

    private static Object identity(CalendarChangeTracker.Event e) {
        return e == null ? JSONObject.NULL : new JSONArray().put(e.eventId()).put(e.start()).put(e.end())
                .put(e.title()).put(e.location()).put(e.allDay()).put(e.declined()).put(e.cancelled());
    }

    private static Object bounded(CalendarChangeTracker.Event e, long observedAt) throws Exception {
        if (e == null) return JSONObject.NULL;
        String title = clip(e.title()), location = clip(e.location());
        return new JSONObject().put("eventId", e.eventId()).put("title", title).put("start", e.start()).put("end", e.end())
                .put("location", location).put("observedAt", observedAt)
                .put("truncated", !Objects.equals(title, e.title()) || !Objects.equals(location, e.location()));
    }

    private static String clip(String value) {
        if (value == null) return "";
        return value.substring(0, value.offsetByCodePoints(0, Math.min(TEXT_CODEPOINTS, value.codePointCount(0, value.length()))));
    }

    static JSONObject snapshot(CalendarChangeTracker.Event e) throws Exception {
        return new JSONObject().put("eventId", e.eventId()).put("start", e.start()).put("end", e.end())
                .put("title", e.title()).put("location", e.location()).put("allDay", e.allDay())
                .put("declined", e.declined()).put("cancelled", e.cancelled());
    }

    static CalendarChangeTracker.Event event(JSONObject e) throws Exception {
        return new CalendarChangeTracker.Event(e.getLong("eventId"), e.getLong("start"), e.getLong("end"),
                e.optString("title"), e.optString("location"), e.optBoolean("allDay"), e.optBoolean("declined"), e.optBoolean("cancelled"));
    }
}
