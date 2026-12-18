package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import org.json.JSONObject;

/** One monotonic foreground interval per Android user. No activity or unmonitored app history. */
final class AppBudgetClock {
    private final JSONObject clock;
    private final JSONObject rules;
    final long midnight, nextMidnight;
    final String day;

    AppBudgetClock(JSONObject rules, JSONObject clock, long now, ZoneId zone) {
        this.rules = rules;
        this.clock = clock;
        var date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        day = date.toString();
        midnight = date.atStartOfDay(zone).toInstant().toEpochMilli();
        nextMidnight = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
    }

    /** Only the observer supplies foreground and elapsed time. A query advances a detached copy. */
    void advance(long now, long elapsed, int boot, String foreground, long recoveredUntil) throws Exception {
        String previous = clock.optString("active");
        String active = foreground != null && rules.has(foreground) ? foreground : "";
        boolean sameDay = day.equals(clock.optString("day"));
        if (!sameDay) {
            // Keep the last day's receipts when crossing a time zone and back. Don't retain
            // yesterday's foreground history or grant another alert for the same calendar date.
            JSONObject sent = day.equals(clock.optString("previousDay"))
                    ? clock.getJSONObject("previousSent") : new JSONObject();
            clock.put("previousDay", clock.optString("day")).put("previousSent", clock.optJSONObject("sent"));
            clock.put("day", day).put("used", new JSONObject()).put("sent", sent);
        }
        if (!clock.has("installedAt")) clock.put("installedAt", now); // Migration of pre-monitor rules.
        boolean sameBoot = boot >= 0 && boot == clock.optInt("boot", -1);
        long delta = sameBoot ? Math.max(0, elapsed - clock.optLong("elapsed", elapsed)) : 0;
        // Clip a delayed midnight callback to the new civil day, including on DST transitions.
        long end = Math.min(now, recoveredUntil);
        long credit = Math.max(0, Math.min(delta - (now - end), end - midnight));
        if (rules.has(previous)) {
            clock.getJSONObject("used").put(previous, Math.min(now - midnight, used(previous) + credit));
        }
        long session = sameDay && previous.equals(active) && sameBoot && end == now
                ? clock.optLong("sessionMs") : 0;
        clock.put("sessionMs", !active.isEmpty() && previous.equals(active) && end == now
                ? Math.min(used(active), session + credit) : 0);
        clock.put("active", active).put("wall", now).put("elapsed", elapsed).put("boot", boot);
    }

    long used(String pkg) throws Exception { return clock.getJSONObject("used").optLong(pkg); }
    long session(String pkg) { return pkg.equals(clock.optString("active")) ? clock.optLong("sessionMs") : 0; }
    long since(String pkg) throws Exception {
        return rules.getJSONObject(pkg).optLong("monitoringSince", clock.getLong("installedAt"));
    }
    boolean sent(String pkg) throws Exception { return clock.getJSONObject("sent").has(pkg); }
    void markSent(String pkg) throws Exception { clock.getJSONObject("sent").put(pkg, true); }
    long remaining(String pkg) throws Exception {
        return rules.getJSONObject(pkg).getLong("dailyLimitMinutes") * 60_000L - used(pkg);
    }
    boolean due(String pkg) throws Exception { return !sent(pkg) && remaining(pkg) <= 0; }

    long delay(long now) throws Exception {
        String active = clock.optString("active");
        if (active.isEmpty()) return Long.MAX_VALUE;
        long left = remaining(active);
        return !sent(active) && left > 0 ? Math.min(nextMidnight - now, left) : nextMidnight - now;
    }
}
