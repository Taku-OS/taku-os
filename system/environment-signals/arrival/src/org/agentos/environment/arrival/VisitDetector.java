// SPDX-License-Identifier: Apache-2.0
package org.agentos.environment.arrival;

/** One stationary cluster, independent of the separate one-shot arrival watches. */
final class VisitDetector {
    static final long DWELL = 300_000, LEAVE = 120_000, GAP = 600_000;
    static final int RADIUS = 100;
    // Repeated errors from a single nearby cell or Wi-Fi location can look like a second stop.
    private static final int NEARBY = 400, EXIT_MARGIN = 25;
    private static final long NEARBY_DWELL = 420_000;
    record Fix(long time, double lat, double lon, float accuracy) {
        boolean valid() {
            return time > 0 && Math.abs(lat) <= 90 && Math.abs(lon) <= 180
                    && accuracy > 0 && accuracy <= 100;
        }
        boolean approximate() { return accuracy > 65; }
        double distance(Fix other) {
            double a = Math.sin(Math.toRadians(lat - other.lat) / 2);
            double b = Math.sin(Math.toRadians(lon - other.lon) / 2);
            double h = a * a + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(other.lat)) * b * b;
            return 12_742_000 * Math.asin(Math.sqrt(Math.min(1, h)));
        }
    }
    record Track(Fix anchor, long seen, long inside, Fix outside, int samples, int outsideSamples, String provider) {
        boolean confirmed() {
            if (anchor.approximate()) return samples >= 5 && inside - anchor.time >= 480_000;
            return samples >= 3 && inside - anchor.time >= DWELL;
        }
        boolean stale(long now) { return now < seen || now - inside > GAP; }
        boolean pendingIn(long from, long to) {
            // The most recent sample is an observation, including for a one-fix candidate.
            return !confirmed() && anchor.time < to && seen >= from;
        }
    }
    record Step(Track track, long closedAt, boolean interrupted) {}

    static Step sample(Track current, Fix fix) {
        return sample(current, fix, "gps");
    }

    static Step sample(Track current, Fix fix, String provider) {
        if (!fix.valid() || current != null && fix.time <= current.seen) return new Step(current, 0, false);
        if (!"gps".equals(provider) && !"fused".equals(provider) && !"network".equals(provider))
            return new Step(current, 0, false);
        if (fix.approximate() && "gps".equals(provider)) return new Step(current, 0, false);
        // Prefer a fresh GPS observation. A weaker source must not displace it or count
        // the same measurement twice. An invalid fix never extends the preference.
        if (current != null && !provider.equals(current.provider)
                && !(current.anchor.approximate() && !fix.approximate())) {
            long age = fix.time - current.seen;
            if (("gps".equals(current.provider) && age <= 135_000)
                    || ("fused".equals(current.provider) && "network".equals(provider) && age <= 75_000))
                return new Step(current, 0, false);
        }
        Track fresh = new Track(fix, fix.time, fix.time, null, 1, 0, provider);
        if (current == null) return new Step(fresh, 0, false);
        if (current.stale(fix.time)) return new Step(fresh, current.inside, true);
        double distance = current.anchor.distance(fix);
        if (!current.confirmed() && current.anchor.approximate() != fix.approximate()) {
            // Weak fixes never promote a candidate to a precise visit.
            if (fix.approximate() && fix.time - current.seen <= 180_000) return new Step(current, 0, false);
            return new Step(fresh, 0, false);
        }
        if (fix.approximate() && distance > 50) {
            // A coarse jump cannot announce a departure or extend the last known time.
            return current.confirmed() ? new Step(current, 0, false) : new Step(fresh, 0, false);
        }
        if (distance <= RADIUS + (current.confirmed() ? EXIT_MARGIN : 0)) {
            return new Step(new Track(current.anchor, fix.time, fix.time, null, current.samples + 1, 0, provider), 0, false);
        }
        if (!current.confirmed()) return new Step(fresh, 0, false);

        Fix outside = null;
        int count = 0;
        if (distance > 150 + fix.accuracy) {
            outside = current.outside == null ? fix : current.outside;
            count = current.outsideSamples + 1;
            boolean clustered = outside.distance(fix) <= RADIUS;
            // A jump straight to another nearby cluster is ambiguous. Wait for sustained
            // evidence there, while preserving the first observation as the transition.
            boolean nearby = clustered && distance <= NEARBY && current.anchor.distance(outside) <= NEARBY;
            if (fix.time - outside.time >= (nearby ? NEARBY_DWELL : LEAVE) && (!nearby || count >= 3)) {
                if (clustered) fresh = new Track(outside, fix.time, fix.time, null, count, 0, provider);
                return new Step(fresh, outside.time, false);
            }
        }
        return new Step(new Track(current.anchor, fix.time, current.inside, outside, current.samples, count, provider), 0, false);
    }

    private VisitDetector() {}
}
