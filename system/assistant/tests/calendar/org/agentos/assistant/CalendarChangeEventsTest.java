package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** Host-only inputs exercise the production diff/outbox and meeting-window policy. */
public final class CalendarChangeEventsTest {
    private static final long NOW = 1_800_000_000_000L, MINUTE = 60_000;
    private static int checks;
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
    private static CalendarChangeTracker.Event event(long minutes, String title, String location) {
        return new CalendarChangeTracker.Event(42, NOW + minutes * MINUTE, NOW + (minutes + 30) * MINUTE, title, location, false, false, false);
    }
    private static CalendarEventWindow.Instance instance(CalendarChangeTracker.Event e) {
        return new CalendarEventWindow.Instance(e.eventId(), e.start(), e.allDay(), e.declined());
    }
    public static void main(String[] args) throws Exception {
        var online = event(10, "Online meeting", "");
        JSONObject baseline = CalendarChangeEvents.advance(new JSONObject(), List.of(online), NOW);
        check(baseline.getJSONArray("pending").length() == 0, "first nonempty baseline never floods adds");
        check(baseline.getBoolean("baselineInitialized"), "baseline saved even without publishing");
        JSONObject empty = CalendarChangeEvents.advance(new JSONObject(), List.of(), NOW);
        JSONObject added = CalendarChangeEvents.advance(empty, List.of(online), NOW + 1);
        check(added.getJSONArray("pending").length() == 1, "empty initialized calendar detects a real addition");
        JSONObject request = added.getJSONArray("pending").getJSONObject(0), payload = request.getJSONObject("payload");
        check(request.getString("source").equals("calendar_change") && request.getString("matchKey").equals("added"), "real bus envelope");
        check(payload.isNull("before") && payload.getJSONObject("after").getLong("start") == online.start(), "added snapshots");
        check(payload.getJSONObject("after").getLong("observedAt") == NOW + 1, "observation timestamp");
        JSONObject repeated = CalendarChangeEvents.advance(new JSONObject(added.toString()), List.of(online), NOW + 2);
        check(repeated.getJSONArray("pending").length() == 1 && repeated.getInt("changeCount") == 0, "restart preserves outbox without duplicate diffs");
        check(repeated.getJSONArray("pending").getJSONObject(0).getString("dedupeKey").equals(request.getString("dedupeKey")), "retry preserves dedupe identity");
        var moved = event(6, "Revised title", "Zoom");
        JSONObject rescheduled = CalendarChangeEvents.advance(baseline, List.of(moved), NOW + 3);
        check(rescheduled.getInt("changeCount") == 2, "combined time and location edit produces two deltas");
        Set<String> keys = new HashSet<>();
        for (int i = 0; i < 2; i++) {
            JSONObject delta = rescheduled.getJSONArray("pending").getJSONObject(i);
            keys.add(delta.getString("dedupeKey"));
            JSONObject data = delta.getJSONObject("payload");
            check(data.getJSONObject("before").getLong("start") == online.start() && data.getJSONObject("after").getLong("start") == moved.start(), "exact before/after times");
            check(data.getJSONObject("before").getLong("observedAt") == NOW, "before retains previous scan timestamp");
            var change = new CalendarChangeTracker.Change(delta.getString("matchKey"), online, moved);
            check(CalendarChangeEvents.message(change, NOW, NOW + 3).getString("dedupeKey").equals(delta.getString("dedupeKey")), "deterministic per-kind dedupe");
            check(!CalendarChangeEvents.message(change, NOW, NOW + 4).getString("dedupeKey").equals(delta.getString("dedupeKey")), "later identical transition is distinct");
        }
        check(keys.size() == 2, "kinds cannot deduplicate each other");
        JSONObject removed = CalendarChangeEvents.advance(baseline, List.of(), NOW + 4).getJSONArray("pending").getJSONObject(0);
        check(removed.getString("matchKey").equals("cancelled") && removed.getJSONObject("payload").isNull("after"), "cancellation snapshot");
        check(CalendarChangeEvents.advance(baseline, List.of(), online.start()).getInt("changeCount") == 0, "time passing is not cancellation");
        check(CalendarChangeTracker.snapshot(List.of(online), NOW).size() == 1 && CalendarEventWindow.due(instance(online), NOW), "no physical location required for online meeting");
        var distant = event(120, "Meeting", "");
        check(!CalendarEventWindow.due(instance(distant), NOW) && CalendarEventWindow.due(instance(event(8, "Meeting", "")), NOW), "+2h to +8m becomes due");
        Set<CalendarEventWindow.Instance> published = Set.of(instance(online));
        check(!published.contains(instance(moved)) && CalendarEventWindow.due(instance(moved), NOW), "+10m to +6m cannot be swallowed by published occurrence");
        check(CalendarEventWindow.nextScan(List.of(instance(distant)), NOW, false) == NOW + CalendarEventWindow.MAX_SLEEP_MS, "moving later rearms scan instead of remaining due");
        check(instance(online).equals(instance(event(10, "New title", "Google Meet"))), "metadata alone retains once-per-occurrence reminder contract");
        for (String large : List.of("\u0001".repeat(4000), "中".repeat(4000), "😀".repeat(4000), "\\\"".repeat(4000))) {
            var a = event(8, large, large); var b = event(9, large + "b", large + "b");
            JSONObject data = CalendarChangeEvents.message(new CalendarChangeTracker.Change("rescheduled", a, b), NOW, NOW + 1).getJSONObject("payload");
            check(data.toString().getBytes(StandardCharsets.UTF_8).length < 8192, "escaped UTF-8 payload stays below bus limit");
            String title = data.getJSONObject("before").getString("title");
            check(title.codePointCount(0, title.length()) == 256 && data.getJSONObject("before").getBoolean("truncated"), "codepoint clipping is explicit");
            check(!Character.isHighSurrogate(title.charAt(title.length() - 1)), "no split surrogate pair");
        }
        var longA = event(10, "a".repeat(300), "x"); var longB = event(10, "a".repeat(300) + "b", "x");
        check(!CalendarChangeEvents.message(new CalendarChangeTracker.Change("added", null, longA), NOW, NOW).getString("dedupeKey")
                .equals(CalendarChangeEvents.message(new CalendarChangeTracker.Change("added", null, longB), NOW, NOW).getString("dedupeKey")), "identity uses unclipped source fields");
        JSONArray full = new JSONArray(); for (int i = 0; i < CalendarChangeEvents.MAX_PENDING; i++) full.put(request);
        empty.put("pending", full);
        try { CalendarChangeEvents.advance(empty, List.of(online), NOW + 1); throw new AssertionError("outbox overflow accepted"); }
        catch (IllegalStateException expected) { check(empty.getJSONArray("snapshot").length() == 0, "overflow never advances input baseline"); }
        System.out.println("CalendarChangeEventsTest: " + checks + " checks passed");
    }
}
