package org.agentos.assistant;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.UserManager;
import android.provider.CalendarContract;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** Android adapter around the pure core. Persistent state is the sole API and delivery source of truth. */
final class DepartureCoordinator {
    static final String TAG = "TakuDeparture";
    private static final RouteEstimateProvider ROUTES = new DepartureRouteEstimator();
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("calendar_departure", Context.MODE_PRIVATE); }
    private static JSONObject state(Context c) throws Exception { return new JSONObject(prefs(c).getString("state", "{}")); }
    private static void save(Context c, JSONObject state) {
        if (!prefs(c).edit().putString("state", state.toString()).commit()) throw new IllegalStateException("DEPARTURE_STATE_WRITE_FAILED");
    }
    static JSONObject call(Context c, String method, JSONObject input) throws Exception {
        Set<String> keys = switch (method) {
            case "departure_config" -> Set.of("enabled", "bufferMinutes");
            case "departure_dismiss" -> Set.of("eventId");
            case "departure_status", "departure_list", "departure_scan" -> Set.of();
            default -> throw new IllegalArgumentException("CALENDAR_ACTION_UNSUPPORTED");
        };
        for (Iterator<String> it = input.keys(); it.hasNext();) if (!keys.contains(it.next())) throw new IllegalArgumentException("DEPARTURE_ARGUMENT_INVALID");
        if (method.equals("departure_config") && input.length() > 0) {
            SharedPreferences.Editor edit = prefs(c).edit();
            if (input.has("bufferMinutes")) edit.putInt("bufferMinutes", DeparturePlanner.buffer(input.get("bufferMinutes")));
            if (input.has("enabled")) {
                if (!(input.get("enabled") instanceof Boolean)) throw new IllegalArgumentException("DEPARTURE_ARGUMENT_INVALID");
                edit.putBoolean("enabled", input.getBoolean("enabled"));
            }
            if (!edit.commit()) throw new IllegalStateException("DEPARTURE_STATE_WRITE_FAILED");
            CalendarChangeObserverJob.request(c, "config");
        }
        if (method.equals("departure_dismiss")) {
            Object id = input.opt("eventId");
            if (!(id instanceof Number n) || n.longValue() <= 0 || n.doubleValue() != n.longValue()) throw new IllegalArgumentException("DEPARTURE_ARGUMENT_INVALID");
            if (!prefs(c).edit().putBoolean("dismiss." + n.longValue(), true).commit()) throw new IllegalStateException("DEPARTURE_STATE_WRITE_FAILED");
            CalendarChangeObserverJob.request(c, "dismiss");
        }
        if (method.equals("departure_scan")) CalendarChangeObserverJob.request(c, "api");
        JSONObject saved = state(c);
        if (method.equals("departure_list")) return new JSONObject().put("entries", saved.optJSONObject("entries") == null ? new JSONObject() : saved.getJSONObject("entries"))
                .put("changes", saved.optJSONArray("changes") == null ? new JSONArray() : saved.getJSONArray("changes"))
                .put("lastScanAt", saved.optLong("lastScanAt")).put("error", saved.optString("error"));
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        return new JSONObject().put("enabled", prefs(c).getBoolean("enabled", true)).put("bufferMinutes", prefs(c).getInt("bufferMinutes", 10))
                .put("routeSource", DepartureRouteEstimator.SOURCE).put("trafficIncluded", false)
                .put("lastScanAt", saved.optLong("lastScanAt")).put("reason", saved.optString("reason")).put("error", saved.optString("error"))
                .put("exactAlarms", alarms != null && alarms.canScheduleExactAlarms()).put("observerJobId", CalendarChangeObserverJob.OBSERVE)
                .put("queued", method.equals("departure_scan"));
    }

    static synchronized void scan(Context c, String reason) {
        long now = System.currentTimeMillis();
        if (!c.getSystemService(UserManager.class).isUserUnlocked()) return;
        JSONObject saved;
        try { saved = state(c); } catch (Exception invalid) { Log.e(TAG, "DEPARTURE_STATE_INVALID", invalid); return; }
        try {
            Map<Long, CalendarChangeTracker.Event> current = CalendarChangeTracker.snapshot(read(c, now), now);
            Map<Long, CalendarChangeTracker.Event> before = new TreeMap<>();
            JSONArray snapshot = saved.optJSONArray("snapshot");
            if (snapshot != null) for (int i = 0; i < snapshot.length(); i++) {
                var e = event(snapshot.getJSONObject(i));
                // Passage of time is not cancellation; drop already-started events from the prior baseline.
                if (e.start() > now) before.put(e.eventId(), e);
            }
            JSONArray changes = new JSONArray();
            for (var change : CalendarChangeTracker.diff(snapshot == null ? null : before, current)) {
                var e = change.after() == null ? change.before() : change.after();
                changes.put(new JSONObject().put("kind", change.kind()).put("eventId", e.eventId()).put("observedAt", now));
                Log.i(TAG, change.kind() + " event=" + e.eventId() + " observedAt=" + now + " reason=" + reason);
            }
            JSONObject entries = saved.optJSONObject("entries");
            if (entries == null) { entries = new JSONObject(); saved.put("entries", entries); }
            DepartureDelivery delivery = new AndroidDepartureDelivery(c);
            boolean enabled = prefs(c).getBoolean("enabled", true);
            int buffer = prefs(c).getInt("bufferMinutes", 10);
            boolean retry = false;
            List<String> ids = new ArrayList<>(); entries.keys().forEachRemaining(ids::add);
            for (String id : ids) if (!enabled || !current.containsKey(Long.parseLong(id))) {
                cancel(c, Long.parseLong(id));
                try { delivery.retract(Long.parseLong(id)); entries.remove(id); prefs(c).edit().remove("dismiss." + id).commit(); }
                catch (Exception failure) { entries.getJSONObject(id).put("error", code(failure)); retry = true; }
            }
            if (enabled) for (var e : current.values()) {
                String id = Long.toString(e.eventId());
                JSONObject old = entries.optJSONObject(id);
                String generation = id + ":" + e.start() + ":" + UUID.nameUUIDFromBytes((e.location() + ":" + buffer).getBytes(StandardCharsets.UTF_8));
                boolean changed = old == null || !generation.equals(old.optString("generation"));
                JSONObject entry = old == null ? new JSONObject().put("createdAt", now) : old;
                entries.put(id, entry);
                try {
                    if (changed && old != null) {
                        // A moved-later event retracts immediately. Location changes replace the same card
                        // atomically once the new route is known (and retract on failure below).
                        if (entry.has("event") && e.start() > entry.getJSONObject("event").getLong("start")) {
                            delivery.retract(e.eventId()); entry.remove("published");
                        }
                        cancel(c, e.eventId());
                        entry.remove("route"); entry.remove("bus"); entry.remove("notified"); entry.remove("dismissed");
                        prefs(c).edit().remove("dismiss." + id).commit();
                    }
                    entry.put("event", json(e)).put("generation", generation).put("bufferMinutes", buffer);
                    if (DeparturePlanner.remainsDismissed(changed, prefs(c).getBoolean("dismiss." + id, false) || entry.optBoolean("dismissed"),
                            !changed && entry.optBoolean("published") && delivery.dismissed(e.eventId()))) {
                        delivery.retract(e.eventId()); cancel(c, e.eventId()); entry.remove("published"); entry.remove("notified");
                        entry.put("dismissed", true).put("status", "dismissed"); continue;
                    }
                    DepartureRouteEstimator.physical(e.location());
                    boolean titleChanged = before.containsKey(e.eventId()) && !before.get(e.eventId()).title().equals(e.title());
                    long at = System.currentTimeMillis();
                    if (!changed && !reason.equals("config") && !reason.equals("api") && !reason.equals("boot")
                            && !titleChanged && entry.optLong("refreshAt") > at && (!entry.has("leaveAt") || entry.getLong("leaveAt") > at || entry.optBoolean("published"))) continue;
                    RouteEstimateProvider.Estimate route;
                    if (!changed && entry.has("route") && at - entry.getJSONObject("route").getLong("observedAt") < 30_000) route = route(entry.getJSONObject("route"));
                    else route = ROUTES.estimate(e.location(), DepartureLocation.current(c), at);
                    at = System.currentTimeMillis();
                    // Re-read the source after a network round trip. Never deliver a deleted or edited event.
                    var fresh = CalendarChangeTracker.snapshot(read(c, at), at).get(e.eventId());
                    if (!e.equals(fresh) || !prefs(c).getBoolean("enabled", true) || prefs(c).getInt("bufferMinutes", 10) != buffer) {
                        retry = true; continue;
                    }
                    var plan = DeparturePlanner.plan(e, route, buffer, at);
                    entry.put("route", json(route)).put("leaveAt", plan.leaveAt()).put("refreshAt", plan.refreshAt())
                            .put("status", plan.due() ? "due" : "scheduled").put("error", "");
                    alarm(c, e.eventId(), "refresh", plan.refreshAt());
                    alarm(c, e.eventId(), "departure", plan.due() ? e.start() : plan.leaveAt());
                    if (!plan.due()) {
                        if (entry.optBoolean("published")) { delivery.retract(e.eventId()); entry.remove("published"); entry.remove("notified"); }
                    } else {
                        delivery.card(entry); entry.put("published", true); entry.put("status", "delivered");
                        save(c, saved);
                        if (!entry.has("bus")) entry.put("bus", delivery.publish(entry));
                        if (!entry.optBoolean("notified")) { delivery.notify(entry); entry.put("notified", true); }
                        Log.i(TAG, "delivered event=" + id + " leaveAt=" + plan.leaveAt() + " at=" + at + " reason=" + reason);
                    }
                } catch (Exception failure) {
                    String error = code(failure); entry.put("error", error).put("status", "unavailable");
                    cancel(c, e.eventId());
                    // A stale ETA must not stay on a visible card after its inputs become unavailable.
                    if (entry.optBoolean("published") && (!entry.has("route") || System.currentTimeMillis() - entry.getJSONObject("route").optLong("observedAt") > DeparturePlanner.ROUTE_MAX_AGE_MS)) {
                        try { delivery.retract(e.eventId()); entry.remove("published"); } catch (Exception ignored) { }
                    }
                    if (!error.equals("DEPARTURE_LOCATION_REQUIRED") && !error.equals("DEPARTURE_VIRTUAL_LOCATION")) retry = true;
                    Log.w(TAG, "event=" + id + " " + error);
                }
                save(c, saved);
            }
            JSONArray next = new JSONArray(); for (var e : current.values()) next.put(json(e));
            saved.put("snapshot", next).put("changes", changes).put("lastScanAt", System.currentTimeMillis()).put("reason", reason).put("error", "");
            save(c, saved);
            // Also catches new instances entering the 24 h window, provider downtime and delivery outages.
            alarm(c, 0, "reconcile", System.currentTimeMillis() + (retry ? 60_000 : 30 * 60_000L));
        } catch (Exception failure) {
            try { saved.put("error", code(failure)); save(c, saved); } catch (Exception ignored) { }
            Log.w(TAG, "Scan failed", failure); alarm(c, 0, "reconcile", now + 60_000);
        }
    }
    private static String code(Exception error) {
        String code = error.getMessage();
        return code != null && code.matches("[A-Z][A-Z0-9_]{2,90}") ? code : "DEPARTURE_UNAVAILABLE";
    }
    static List<CalendarChangeTracker.Event> read(Context c, long now) throws Exception {
        Uri.Builder uri = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(uri, now); ContentUris.appendId(uri, now + CalendarChangeTracker.WINDOW_MS);
        String[] projection = {"event_id", "begin", "end", "title", "eventLocation", "allDay", "selfAttendeeStatus", "eventStatus"};
        List<CalendarChangeTracker.Event> events = new ArrayList<>();
        try (Cursor row = c.getContentResolver().query(uri.build(), projection, "visible=1 AND deleted=0", null, "begin ASC")) {
            if (row == null) throw new IllegalStateException("CALENDAR_UNAVAILABLE");
            while (row.moveToNext()) {
                if (events.size() == 500) throw new IllegalStateException("DEPARTURE_TOO_MANY_INSTANCES");
                events.add(new CalendarChangeTracker.Event(row.getLong(0), row.getLong(1), row.getLong(2), row.isNull(3) ? "" : row.getString(3),
                        row.isNull(4) ? "" : row.getString(4), row.getInt(5) != 0, row.getInt(6) == 2, row.getInt(7) == 2));
            }
        }
        return events;
    }
    static JSONObject json(CalendarChangeTracker.Event e) throws Exception {
        return new JSONObject().put("eventId", e.eventId()).put("start", e.start()).put("end", e.end()).put("title", e.title()).put("location", e.location())
                .put("allDay", e.allDay()).put("declined", e.declined()).put("cancelled", e.cancelled());
    }
    static CalendarChangeTracker.Event event(JSONObject e) throws Exception {
        return new CalendarChangeTracker.Event(e.getLong("eventId"), e.getLong("start"), e.getLong("end"), e.getString("title"), e.getString("location"), e.optBoolean("allDay"), e.optBoolean("declined"), e.optBoolean("cancelled"));
    }
    static JSONObject json(RouteEstimateProvider.Estimate r) throws Exception {
        var f = r.origin();
        return new JSONObject().put("destination", r.destination()).put("resolvedAddress", r.resolvedAddress()).put("latitude", r.latitude()).put("longitude", r.longitude())
                .put("durationMs", r.durationMs()).put("distanceMeters", r.distanceMeters()).put("observedAt", r.observedAt()).put("source", r.source()).put("trafficIncluded", r.trafficIncluded())
                .put("origin", new JSONObject().put("latitude", f.latitude()).put("longitude", f.longitude()).put("accuracyMeters", f.accuracyMeters()).put("observedAt", f.observedAt()).put("ageMs", f.ageMs()).put("mock", f.mock()).put("provider", f.provider()));
    }
    private static RouteEstimateProvider.Estimate route(JSONObject r) throws Exception {
        JSONObject f = r.getJSONObject("origin");
        return new RouteEstimateProvider.Estimate(r.getString("destination"), r.getString("resolvedAddress"), r.getDouble("latitude"), r.getDouble("longitude"), r.getLong("durationMs"), r.getDouble("distanceMeters"), r.getLong("observedAt"), r.getString("source"), r.getBoolean("trafficIncluded"),
                new RouteEstimateProvider.Fix(f.getDouble("latitude"), f.getDouble("longitude"), f.getDouble("accuracyMeters"), f.getLong("observedAt"), f.getLong("ageMs"), f.getBoolean("mock"), f.getString("provider")));
    }
    private static PendingIntent pending(Context c, long id, String stage) {
        return PendingIntent.getBroadcast(c, 0, new Intent(c, DepartureAlarmReceiver.class).setAction("org.agentos.assistant.DEPARTURE")
                .setData(Uri.parse("taku-departure://alarm/" + id + "/" + stage)), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    private static void alarm(Context c, long id, String stage, long at) {
        AlarmManager alarms = c.getSystemService(AlarmManager.class); if (alarms == null) return;
        try {
            if (alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(c, id, stage));
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(c, id, stage));
        } catch (SecurityException failure) { Log.w(TAG, "DEPARTURE_EXACT_ALARM_DENIED"); }
    }
    private static void cancel(Context c, long id) {
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        if (alarms != null) for (String stage : new String[]{"departure", "refresh"}) alarms.cancel(pending(c, id, stage));
    }
}
