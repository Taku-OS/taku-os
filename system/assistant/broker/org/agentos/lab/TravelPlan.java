package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONObject;

/** Provider-independent calculation from explicitly attributed calendar/route observations. No network guesses. */
final class TravelPlan {
    static final long MAX_AGE_MS = 5 * 60_000L;
    static final long DAY_MS = 86_400_000L;
    private TravelPlan() {}

    static long integer(JSONObject in, String key, long min, long max) throws IOException {
        Object value = in.opt(key);
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.doubleValue() != n.longValue() || n.longValue() < min || n.longValue() > max)
            throw new IOException("TRAVEL_INVALID_" + key);
        return n.longValue();
    }

    static String text(JSONObject in, String key, int max) throws IOException {
        if (!(in.opt(key) instanceof String s) || s.isBlank() || s.length() > max
                || s.codePoints().anyMatch(Character::isISOControl)) throw new IOException("TRAVEL_INVALID_" + key);
        return s.strip();
    }

    static void only(JSONObject in, String... fields) throws IOException {
        Set<String> allowed = Set.of(fields);
        for (java.util.Iterator<String> it = in.keys(); it.hasNext();) if (!allowed.contains(it.next())) throw new IOException("TRAVEL_UNSUPPORTED_FIELD");
    }

    static JSONObject calculate(JSONObject in, long now) throws Exception {
        only(in, "action", "event", "route", "bufferMinutes");
        JSONObject event = in.getJSONObject("event"), route = in.getJSONObject("route");
        only(event, "id", "start", "location", "allDay", "cancelled", "declined");
        only(route, "origin", "destination", "mode", "durationSeconds", "trafficDurationSeconds", "observedAt", "source");
        String id = text(event, "id", 128), location = text(event, "location", 500);
        for (String f : new String[]{"allDay", "cancelled", "declined"}) {
            if (event.has(f) && !(event.opt(f) instanceof Boolean)) throw new IOException("TRAVEL_INVALID_" + f);
            if (event.optBoolean(f)) throw new IOException("TRAVEL_EVENT_NOT_ELIGIBLE");
        }
        if (location.matches("(?i).*\\b(?:https?://|tel:|mailto:).*")) throw new IOException("TRAVEL_VIRTUAL_LOCATION");
        long start = integer(event, "start", 1, 253402300799999L);
        if (start <= now || start - now > 7 * DAY_MS) throw new IOException("TRAVEL_EVENT_OUTSIDE_WINDOW");
        String destination = text(route, "destination", 500);
        if (!location.equals(destination)) throw new IOException("TRAVEL_DESTINATION_MISMATCH");
        String origin = text(route, "origin", 500), source = text(route, "source", 200), mode = text(route, "mode", 24);
        if (!Set.of("driving", "walking", "bicycling", "transit", "two-wheeler").contains(mode)) throw new IOException("TRAVEL_INVALID_MODE");
        long observed = integer(route, "observedAt", 1, 253402300799999L);
        if (observed > now || now - observed > MAX_AGE_MS) throw new IOException("TRAVEL_ROUTE_STALE");
        long base = integer(route, "durationSeconds", 1, 7 * 86400);
        boolean traffic = route.has("trafficDurationSeconds");
        long seconds = traffic ? integer(route, "trafficDurationSeconds", 1, 7 * 86400) : base;
        long buffer = in.has("bufferMinutes") ? integer(in, "bufferMinutes", 0, 180) : 10;
        long leave = start - seconds * 1000 - buffer * 60_000;
        // Wake no later than the observation's expiry. The existing event wait has a 60 s floor.
        long refresh = Math.min(leave, observed + MAX_AGE_MS);
        long waitSeconds = Math.max(0, (refresh - now) / 1000);
        return new JSONObject().put("eventId", id).put("eventStart", start).put("destination", destination)
                .put("origin", origin).put("mode", mode).put("source", source).put("observedAt", observed)
                .put("durationSeconds", seconds).put("trafficIncluded", traffic).put("bufferMinutes", buffer)
                .put("leaveAt", leave).put("arrivalIfLeavingNow", now + seconds * 1000)
                .put("lateBySeconds", Math.max(0, (now - leave + 999) / 1000))
                .put("leaveNow", leave <= now).put("refreshAt", refresh)
                .put("waitSeconds", waitSeconds >= 60 ? waitSeconds : 0)
                .put("requiresRefresh", waitSeconds < 60 && leave > now)
                .put("liveTrafficQueried", false).put("navigationStarted", false);
    }
}
