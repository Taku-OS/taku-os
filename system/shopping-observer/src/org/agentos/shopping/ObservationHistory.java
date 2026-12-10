// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;

/** Preserve the global intervals across service restarts. Per-visit dedup lives in ObservationPolicy. */
final class ObservationHistory {
    private static final long INTERVAL = 60_000;

    private static SharedPreferences store(Context context) {
        return context.getSharedPreferences("observation-history", Context.MODE_PRIVATE);
    }

    static synchronized boolean suppressed(Context context) {
        return recent(context, store(context), "published");
    }

    static synchronized void published(Context context) {
        write(context, store(context), "published").apply();
    }

    static synchronized boolean visionCoolingDown(Context context) {
        return recent(context, store(context), "vision");
    }

    /** Commit before the paid call; a storage failure cannot authorize work. */
    static synchronized boolean claimVision(Context context) {
        SharedPreferences history = store(context);
        if (recent(context, history, "vision")) return false;
        return write(context, history, "vision").commit();
    }

    private static int boot(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    private static SharedPreferences.Editor write(Context context, SharedPreferences history, String key) {
        return history.edit().putLong(key, System.currentTimeMillis())
            .putLong(key + "-boot", boot(context)).putLong(key + "-elapsed", SystemClock.elapsedRealtime());
    }

    private static boolean recent(Context context, SharedPreferences history, String key) {
        int boot = boot(context);
        if (boot >= 0 && boot == history.getLong(key + "-boot", -1))
            return recent(history.getLong(key + "-elapsed", -1), SystemClock.elapsedRealtime());
        return recent(history.getLong(key, -1), System.currentTimeMillis());
    }

    private static boolean recent(long at, long now) {
        return at >= 0 && now >= at && now - at < INTERVAL;
    }

    private ObservationHistory() {}
}
