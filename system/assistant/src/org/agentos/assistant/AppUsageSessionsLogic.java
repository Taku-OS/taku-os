package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** One chronological event stream. Android does not identify the display or the actor. */
final class AppUsageSessionsLogic {
    enum Kind {
        RESUME, PAUSE, STOP, LOCK, UNLOCK, SCREEN_OFF, SCREEN_ON,
        SHUTDOWN, STARTUP, USER_STOPPED, USER_UNLOCKED, OTHER
    }
    record Session(String packageName, long startMs, long endMs) {}

    // Match AppUsageProbe.Recovery's allowance for pause A -> resume B -> delayed stop A.
    private static final long NAVIGATION_MS = 1_000;
    private final long from, to;
    private final Predicate<String> visible;
    private final List<Session> rows = new ArrayList<>();
    private long last, start, paused = -1;
    private int scanned;
    private String owner, activity;
    private boolean locked, screenOff, stopped;

    AppUsageSessionsLogic(long from, long to, Predicate<String> visible) {
        this.from = from;
        this.to = to;
        this.visible = visible;
    }

    void accept(long at, Kind kind, String pkg, String name) {
        if (++scanned > 200_000) throw new IllegalStateException("USAGE_EVENT_LIMIT");
        if (at < last) throw new IllegalStateException("USAGE_EVENTS_OUT_OF_ORDER");
        if (at >= to) return;
        switch (kind) {
            case RESUME -> resume(at, pkg, name);
            case PAUSE, STOP -> {
                // A late stop from a previous activity cannot close the one now resumed.
                if (owner != null && owner.equals(pkg)
                        && (activity == null || name == null || name.equals(activity))) {
                    if (kind == Kind.STOP) close(at);
                    else if (paused < 0) paused = at;
                }
            }
            case LOCK -> { close(at); locked = true; }
            case UNLOCK -> locked = false;
            case SCREEN_OFF -> { close(at); screenOff = true; }
            case SCREEN_ON -> screenOff = false;
            case SHUTDOWN, USER_STOPPED -> { close(at); stopped = true; }
            case STARTUP, USER_UNLOCKED -> {
                // The prior shutdown or user-stop event may be missing. Don't count downtime.
                close(last);
                stopped = locked = screenOff = false;
            }
            case OTHER -> { }
        }
        last = at;
    }

    private void resume(long at, String pkg, String name) {
        // A switch ends the current app even if the new app is filtered or access is denied.
        if (owner != null && (!owner.equals(pkg) || paused >= 0 && at - paused > NAVIGATION_MS))
            close(at);
        if (owner == null) {
            if (locked || screenOff || stopped || pkg == null || pkg.isBlank() || !visible.test(pkg))
                return;
            start = Math.max(from, at);
            owner = pkg;
        }
        activity = name;
        paused = -1;
    }

    private void close(long at) {
        if (owner == null) return;
        long end = paused >= 0 ? paused : at;
        if (end > start) rows.add(new Session(owner, start, end));
        owner = activity = null;
        paused = -1;
    }

    /** Intervals are positive and non-overlapping, so their insertion order is a stable time order. */
    List<Session> finish() {
        close(to);
        return List.copyOf(rows);
    }
}
