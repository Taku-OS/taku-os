package org.taku.widgets;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** Bound automated shelf replacements per original caller, including failed attempts. */
final class ShelfWriteLimit {
    static final int MAX_WRITES = 30;
    static final long WINDOW_MS = 60_000L;
    private final Map<Integer, ArrayDeque<Long>> attempts = new HashMap<>();

    synchronized boolean allow(int uid, long now) {
        attempts.values().removeIf(times -> {
            while (!times.isEmpty() && now - times.peekFirst() >= WINDOW_MS) times.removeFirst();
            return times.isEmpty();
        });
        ArrayDeque<Long> times = attempts.computeIfAbsent(uid, key -> new ArrayDeque<>());
        if (times.size() >= MAX_WRITES) return false;
        times.addLast(now);
        return true;
    }
}
