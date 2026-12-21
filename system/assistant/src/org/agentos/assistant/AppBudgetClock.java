package org.agentos.assistant;

import java.time.Instant;
import java.time.ZoneId;
import java.util.OptionalLong;
import org.agentos.lab.AppBudgetStore;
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
    void advance(long now, long elapsed, int boot, String foreground) throws Exception {
        // A live observation can use monotonic elapsed time through a wall-clock change.
        advance(now, elapsed, boot, foreground, now, Long.MAX_VALUE);
    }

    /** Recover an interrupted observation only for the interval supported by usage events. */
    void advance(long now, long elapsed, int boot, String foreground, OptionalLong recoveredUntil) throws Exception {
        long end = Math.min(now, recoveredUntil.orElse(now));
        long wallStart = clock.optLong("wall", now);
        long verified = recoveredUntil.isPresent() ? Math.max(0, end - wallStart) : 0;
        advance(now, elapsed, boot, foreground, end, verified);
    }

    private void advance(long now, long elapsed, int boot, String foreground, long end, long maxCredit) throws Exception {
        String previous = clock.optString("active");
        String active = monitors(foreground) ? foreground : "";
        boolean sameDay = day.equals(clock.optString("day"));
        boolean sameBoot = boot >= 0 && boot == clock.optInt("boot", -1);
        long delta = sameBoot ? Math.max(0, elapsed - clock.optLong("elapsed", elapsed)) : 0;
        long credit = Math.min(maxCredit, Math.max(0, delta - (now - end)));
        boolean uninterrupted = maxCredit > 0 && end == now;
        if (!sameDay) {
            // A zone change can move midnight behind the last observation. Finish the open
            // interval in its original zone, splitting at midnight only if it actually passed.
            long boundary = clock.optLong("nextMidnight", midnight);
            long after = Math.min(credit, Math.max(0, end - boundary));
            if (monitors(previous) && credit > after) add(previous, credit - after);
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
        if (monitors(previous) && credit > 0) add(previous, credit);
        long session = sameDay && previous.equals(active) && sameBoot && uninterrupted
                ? clock.optLong("sessionMs") : 0;
        clock.put("sessionMs", !active.isEmpty() && previous.equals(active) && uninterrupted
                ? Math.min(used(active), session + credit) : 0);
        clock.put("active", active).put("wall", now).put("elapsed", elapsed).put("boot", boot);
    }

    private void add(String pkg, long duration) throws Exception {
        clock.getJSONObject("used").put(pkg, used(pkg) + duration);
    }

    long used(String pkg) throws Exception { return clock.getJSONObject("used").optLong(pkg); }
    long session(String pkg) { return pkg.equals(clock.optString("active")) ? clock.optLong("sessionMs") : 0; }
    boolean monitors(String pkg) {
        return AppBudgetStore.monitoringEnabled(rules.optJSONObject(pkg));
    }
    long since(String pkg) throws Exception { return rules.getJSONObject(pkg).getLong("monitoringSince"); }
    boolean sent(String pkg) throws Exception { return clock.getJSONObject("sent").has(pkg); }
    void markSent(String pkg) throws Exception { clock.getJSONObject("sent").put(pkg, true); }
    long remaining(String pkg) throws Exception {
        return rules.getJSONObject(pkg).getLong("dailyLimitMinutes") * 60_000L - used(pkg);
    }
    boolean due(String pkg) throws Exception { return monitors(pkg) && !sent(pkg) && remaining(pkg) <= 0; }

    long delay(long now) throws Exception {
        String active = clock.optString("active");
        if (!monitors(active)) return Long.MAX_VALUE;
        long left = remaining(active);
        return !sent(active) && left > 0 ? Math.min(nextMidnight - now, left) : nextMidnight - now;
    }
}
