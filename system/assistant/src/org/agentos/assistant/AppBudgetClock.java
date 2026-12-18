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
        if (!clock.has("installedAt")) clock.put("installedAt", now); // Migration of pre-monitor rules.
        boolean sameBoot = boot >= 0 && boot == clock.optInt("boot", -1);
        long delta = sameBoot ? Math.max(0, elapsed - clock.optLong("elapsed", elapsed)) : 0;
        long end = Math.min(now, recoveredUntil);
        long credit = Math.max(0, delta - (now - end));
        if (!sameDay) {
            // A zone change can move midnight behind the last observation. Finish the open
            // interval in its original zone, splitting at midnight only if it actually passed.
            long boundary = clock.optLong("nextMidnight", midnight);
            long after = Math.min(credit, Math.max(0, end - boundary));
            if (rules.has(previous) && credit > after) add(previous, credit - after);
            credit = Math.min(after, Math.max(0, end - midnight));

            // Swap one previous date's totals and receipts. Old stores only have previousSent.
            boolean returning = day.equals(clock.optString("previousDay"));
            JSONObject used = returning ? clock.optJSONObject("previousUsed") : null;
            JSONObject sent = returning ? clock.optJSONObject("previousSent") : null;
            clock.put("previousDay", clock.optString("day")).put("previousUsed", clock.optJSONObject("used"))
                    .put("previousSent", clock.optJSONObject("sent"));
            clock.put("day", day).put("used", used == null ? new JSONObject() : used)
                    .put("sent", sent == null ? new JSONObject() : sent);
        }
        clock.put("nextMidnight", nextMidnight);
        if (rules.has(previous) && credit > 0) add(previous, credit);
        long session = sameDay && previous.equals(active) && sameBoot && end == now
                ? clock.optLong("sessionMs") : 0;
        clock.put("sessionMs", !active.isEmpty() && previous.equals(active) && end == now
                ? Math.min(used(active), session + credit) : 0);
        clock.put("active", active).put("wall", now).put("elapsed", elapsed).put("boot", boot);
    }

    private void add(String pkg, long duration) throws Exception {
        clock.getJSONObject("used").put(pkg, used(pkg) + duration);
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
