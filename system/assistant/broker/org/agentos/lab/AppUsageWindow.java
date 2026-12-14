package org.agentos.lab;

import java.util.HashSet;
import java.util.Set;

/** Union of observed resumed activities; never substitutes interval buckets for the requested window. */
final class AppUsageWindow {
    final long from, to;
    private final Set<String> resumed = new HashSet<>();
    private long start = -1, total, last = -1, sessionStart = -1, lastEnd = -1;
    private boolean incomplete;
    AppUsageWindow(long from, long to) { if (from < 1 || to <= from) throw new IllegalArgumentException("INVALID_USAGE_WINDOW"); this.from=from; this.to=to; }
    void event(long at, String activity, int type) {
        if (at < last) throw new IllegalArgumentException("USAGE_EVENTS_OUT_OF_ORDER"); last=at;
        if (at >= to) return;
        if (type == 26 || type == 27 || type == 18) { close(at); resumed.clear(); sessionStart=-1; return; } // shutdown/startup/keyguard
        if (activity == null) activity = "unknown";
        if (type == 1) { if (resumed.isEmpty()) { start=at; if (sessionStart<0 || lastEnd<0 || at-lastEnd>30_000) sessionStart=at; } resumed.add(activity); }
        if (type == 2 || type == 23 || type == 24) {
            if (!resumed.remove(activity)) { if (type == 2 && at >= from) incomplete=true; return; }
            if (resumed.isEmpty()) close(at);
        }
    }
    private void close(long at) { if (start >= 0) total += Math.max(0, Math.min(at,to)-Math.max(start,from)); start=-1; lastEnd=at; }
    long foregroundMs() { return total + (start < 0 ? 0 : Math.max(0,to-Math.max(start,from))); }
    long sessionMs() { return start < 0 ? 0 : Math.max(0,to-sessionStart); }
    // UsageEvents is retained for a limited period and may omit the left boundary; always conservative.
    String coverage() { return "lower_bound"; }
    boolean missingPauseStart() { return incomplete; }
}
