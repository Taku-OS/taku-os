package org.agentos.assistant;

/** Estimate on discovery (up to 24 h ahead), then refresh before departure, never at a fixed T-15. */
final class DepartureSchedulePolicy {
    static long refreshAt(long start, long leaveAt, long now) {
        long monitoring = Math.min(start - 120 * 60_000L, leaveAt - 30 * 60_000L);
        if (now < monitoring) return monitoring;
        if (now < leaveAt - 10 * 60_000L) return Math.min(now + 4 * 60_000L, leaveAt - 10 * 60_000L);
        if (now < leaveAt - 60_000L) return Math.min(now + 60_000L, leaveAt - 60_000L);
        return Math.min(start, now + 60_000L);
    }
}
