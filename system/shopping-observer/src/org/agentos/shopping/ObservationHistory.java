// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.Context;
import android.content.SharedPreferences;
/** Preserve the global intervals across service restarts. Per-visit dedup lives in ObservationPolicy. */
final class ObservationHistory {
    private static final long INTERVAL = 60000;
    private static SharedPreferences store(Context c) { return c.getSharedPreferences("observation-history", Context.MODE_PRIVATE); }
    static synchronized boolean suppressed(Context c, LivePage page) {
        long now = System.currentTimeMillis(); SharedPreferences p = store(c);
        // Old per-item reminder history deliberately has no effect after an upgrade.
        return recent(p.getLong("published", 0), now, INTERVAL);
    }
    static synchronized void published(Context c, LivePage page) {
        store(c).edit().putLong("published", System.currentTimeMillis()).apply();
    }
    static synchronized boolean visionCoolingDown(Context c) {
        return recent(store(c).getLong("vision", 0), System.currentTimeMillis(), INTERVAL);
    }
    /** Commit before the paid call; a storage failure cannot authorize work. */
    static synchronized boolean claimVision(Context c) {
        long now = System.currentTimeMillis();
        SharedPreferences p = store(c);
        if (recent(p.getLong("vision", 0), now, INTERVAL)) return false;
        return p.edit().putLong("vision", now).commit();
    }
    private static boolean recent(long at, long now, long ttl) { return at > 0 && (now < at || now - at < ttl); }
    private ObservationHistory() {}
}
