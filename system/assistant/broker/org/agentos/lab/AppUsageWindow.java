package org.agentos.lab;

import android.app.usage.UsageEvents.Event;
import java.util.HashSet;
import java.util.Set;

/** Union of observed resumed activities; never substitutes interval buckets for the requested window. */
final class AppUsageWindow {
    // This platform event is not exported by android.jar.
    private static final int ACTIVITY_DESTROYED = 24;
    final long from, to;
    private final Set<String> resumed = new HashSet<>();
    private long start = -1, total, last = -1, sessionStart = -1, lastEnd = -1;
    private boolean incomplete;
    AppUsageWindow(long from, long to) { if (from < 1 || to <= from) throw new IllegalArgumentException("INVALID_USAGE_WINDOW"); this.from=from; this.to=to; }
    static boolean endsSession(int type) {
        return type == Event.DEVICE_SHUTDOWN || type == Event.DEVICE_STARTUP || type == Event.KEYGUARD_SHOWN;
    }
    void event(long at, String activity, int type) {
        if (at < last) throw new IllegalArgumentException("USAGE_EVENTS_OUT_OF_ORDER"); last=at;
        if (at >= to) return;
        if (endsSession(type)) { close(at); resumed.clear(); sessionStart=-1; return; }
        if (activity == null) activity = "unknown";
        if (type == Event.ACTIVITY_RESUMED) { if (resumed.isEmpty()) { start=at; if (sessionStart<0 || lastEnd<0 || at-lastEnd>30_000) sessionStart=at; } resumed.add(activity); }
        if (type == Event.ACTIVITY_PAUSED || type == Event.ACTIVITY_STOPPED || type == ACTIVITY_DESTROYED) {
            if (!resumed.remove(activity)) { if (type == Event.ACTIVITY_PAUSED && at >= from) incomplete=true; return; }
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
