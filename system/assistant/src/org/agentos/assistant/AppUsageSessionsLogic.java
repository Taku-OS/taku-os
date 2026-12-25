package org.agentos.assistant;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final Map<String, Integer> pendingStops = new HashMap<>();
    private long last, start, paused = -1;
    private int scanned, ownerInstance;
    private String owner, activity;
    private boolean locked, screenOff, stopped;

    AppUsageSessionsLogic(long from, long to, Predicate<String> visible) {
        this.from = from;
        this.to = to;
        this.visible = visible;
    }

    void accept(long at, Kind kind, String pkg, String name) {
        accept(at, kind, pkg, name, 0);
    }

    void accept(long at, Kind kind, String pkg, String name, int instanceId) {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("OPERATION_CANCELLED");
        if (++scanned > 200_000) throw new IllegalStateException("USAGE_EVENT_LIMIT");
        if (at < last) throw new IllegalStateException("USAGE_EVENTS_OUT_OF_ORDER");
        if (at >= to) return;
        switch (kind) {
            case RESUME -> resume(at, pkg, name, instanceId);
            case PAUSE -> {
                if (matchesCurrent(pkg, name, instanceId) && paused < 0) paused = at;
            }
            case STOP -> stop(at, pkg, name, instanceId);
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

    private boolean matchesCurrent(String pkg, String name, int instanceId) {
        if (owner == null || !owner.equals(pkg)) return false;
        if (ownerInstance != 0 && instanceId != 0) return ownerInstance == instanceId;
        return activity == null || name == null || name.equals(activity);
    }

    private void stop(long at, String pkg, String name, int instanceId) {
        if (owner == null || !owner.equals(pkg)) return;
        if (ownerInstance != 0 && instanceId != 0) {
            if (ownerInstance == instanceId) close(at);
            return;
        }
        // A delayed stop from a prior paused instance of the same class must not close
        // the newer resumed instance that has not paused yet.
        if (paused < 0 && name != null && consumePendingStop(name)) return;
        if (activity == null || name == null || name.equals(activity)) close(at);
        else if (name != null) consumePendingStop(name);
    }

    private boolean consumePendingStop(String name) {
        Integer count = pendingStops.get(name);
        if (count == null || count <= 0) return false;
        if (count == 1) pendingStops.remove(name);
        else pendingStops.put(name, count - 1);
        return true;
    }

    private void resume(long at, String pkg, String name, int instanceId) {
        // A switch ends the current app even if the new app is filtered or access is denied.
        if (owner != null && (!owner.equals(pkg) || paused >= 0 && at - paused > NAVIGATION_MS))
            close(at);
        if (owner == null) {
            if (locked || screenOff || stopped || pkg == null || pkg.isBlank() || !visible.test(pkg))
                return;
            start = Math.max(from, at);
            owner = pkg;
        } else if (paused >= 0 && activity != null && (ownerInstance == 0 || instanceId == 0)) {
            pendingStops.merge(activity, 1, Integer::sum);
        }
        activity = name;
        ownerInstance = instanceId;
        paused = -1;
    }

    private void close(long at) {
        if (owner == null) return;
        long end = paused >= 0 ? paused : at;
        if (end > start) rows.add(new Session(owner, start, end));
        owner = activity = null;
        ownerInstance = 0;
        paused = -1;
        pendingStops.clear();
    }

    /** Intervals are positive and non-overlapping, so their insertion order is a stable time order. */
    List<Session> finish() {
        close(to);
        return List.copyOf(rows);
    }
}
