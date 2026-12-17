package org.agentos.assistant;

import java.util.*;

/** Pure snapshot diff. One nearest future instance per event owns the deterministic Feed card. */
final class CalendarChangeTracker {
    static final long WINDOW_MS = 24 * 60 * 60_000L;
    record Event(long eventId, long start, long end, String title, String location,
                 boolean allDay, boolean declined, boolean cancelled) {
        boolean eligible(long now) {
            return eventId > 0 && !allDay && !declined && !cancelled && start > now && start <= now + WINDOW_MS;
        }
    }
    record Change(String kind, Event before, Event after) {}
    static Map<Long, Event> snapshot(Collection<Event> rows, long now) {
        Map<Long, Event> out = new TreeMap<>();
        for (Event e : rows) if (e.eligible(now))
            out.merge(e.eventId(), e, (a, b) -> a.start() <= b.start() ? a : b);
        return out;
    }
    static List<Change> diff(Map<Long, Event> before, Map<Long, Event> after) {
        List<Change> out = new ArrayList<>();
        // A missing snapshot is initialization; an existing empty snapshot is a real baseline.
        if (before == null) return out;
        for (Event a : before.values()) if (!after.containsKey(a.eventId())) out.add(new Change("cancelled", a, null));
        for (Event b : after.values()) {
            Event a = before.get(b.eventId());
            if (a == null) { out.add(new Change("added", null, b)); continue; }
            if (a.start() != b.start() || a.end() != b.end()) out.add(new Change("rescheduled", a, b));
            if (!Objects.equals(a.location(), b.location())) out.add(new Change("location_changed", a, b));
        }
        return out;
    }
}
