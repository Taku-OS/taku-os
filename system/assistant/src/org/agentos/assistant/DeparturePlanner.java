package org.agentos.assistant;

/** Calendar and route policy, independent of Android, network and delivery. */
final class DeparturePlanner {
    static final long ROUTE_MAX_AGE_MS = 5 * 60_000L;
    record Plan(long leaveAt, long refreshAt, boolean due) {}
    /** Dismissal belongs to an event generation, not every future edit of the same event ID. */
    static boolean remainsDismissed(boolean generationChanged, boolean localDismissed, boolean feedRemoved) {
        return !generationChanged && (localDismissed || feedRemoved);
    }
    static int buffer(Object value) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.doubleValue() != n.intValue() || n.intValue() < 0 || n.intValue() > 180)
            throw new IllegalArgumentException("DEPARTURE_BUFFER_INVALID");
        return n.intValue();
    }
    static Plan plan(CalendarChangeTracker.Event event, RouteEstimateProvider.Estimate route, int bufferMinutes, long now) {
        buffer(bufferMinutes);
        if (!event.eligible(now)) throw new IllegalArgumentException("DEPARTURE_EVENT_INELIGIBLE");
        DepartureRouteEstimator.physical(event.location());
        if (!event.location().equals(route.destination())) throw new IllegalArgumentException("DEPARTURE_DESTINATION_MISMATCH");
        if (route.observedAt() > now || now - route.observedAt() > ROUTE_MAX_AGE_MS)
            throw new IllegalArgumentException("DEPARTURE_ROUTE_STALE");
        if (route.durationMs() <= 0 || route.durationMs() > CalendarChangeTracker.WINDOW_MS)
            throw new IllegalArgumentException("DEPARTURE_DURATION_INVALID");
        long leaveAt = event.start() - route.durationMs() - bufferMinutes * 60_000L;
        return new Plan(leaveAt, DepartureSchedulePolicy.refreshAt(event.start(), leaveAt, now), now >= leaveAt);
    }
}
