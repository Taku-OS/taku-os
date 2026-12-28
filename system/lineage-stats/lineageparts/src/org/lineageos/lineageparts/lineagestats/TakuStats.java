// SPDX-License-Identifier: Apache-2.0
package org.lineageos.lineageparts.lineagestats;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import lineageos.providers.LineageSettings;

import java.util.List;

/** Runs in LineageParts, with its existing per-user device-protected preferences. */
final class TakuStats {
    private static final String TAG = "TakuStats";
    private static final String MIGRATED = "taku_stats_default_off_v1";
    static final String NAMESPACE = "org.lineageos.lineageparts.lineagestats";

    private TakuStats() {}

    // A persisted job can run before the first boot broadcast after an OTA.
    static boolean enabled(Context context) {
        return AnonymousStats.getPreferences(context).getBoolean(MIGRATED, false)
                && LineageSettings.Secure.getInt(context.getContentResolver(),
                        LineageSettings.Secure.STATS_COLLECTION, 0) == 1;
    }

    static boolean migrate(Context context) {
        SharedPreferences prefs = AnonymousStats.getPreferences(context);
        if (prefs.getBoolean(MIGRATED, false)) return true;

        // The old default and an old opt-in are indistinguishable. Reset once,
        // then leave all subsequent changes to the user's secure setting.
        try {
            String key = LineageSettings.Secure.STATS_COLLECTION;
            boolean off = LineageSettings.Secure.getInt(context.getContentResolver(), key, -1) == 0;
            if (!off) {
                off = LineageSettings.Secure.putInt(context.getContentResolver(), key, 0)
                        && LineageSettings.Secure.getInt(context.getContentResolver(), key, -1) == 0;
            }
            boolean cleared = cancelLegacyJobs(context);
            if (!off || !cleared) {
                Log.w(TAG, "Stats migration incomplete, retry at next boot broadcast");
                return false;
            }
            return prefs.edit().remove(AnonymousStats.ANONYMOUS_OPT_IN)
                    .putBoolean(MIGRATED, true).commit();
        } catch (RuntimeException e) {
            Log.w(TAG, "Stats migration failed, retry at next boot broadcast", e);
            return false;
        }
    }

    private static boolean cancelLegacyJobs(Context context) {
        // 1.4.4 used rotating IDs in the system UID's shared default namespace.
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        ComponentName target = new ComponentName(context, StatsUploadJobService.class);
        List<JobInfo> jobs = scheduler.getAllPendingJobs();
        if (jobs == null) return false;
        boolean found = false;
        for (JobInfo job : jobs) {
            if (!target.equals(job.getService())) continue;
            found = true;
            // IDs can be reassigned to other system services after the snapshot.
            JobInfo current = scheduler.getPendingJob(job.getId());
            if (current != null && target.equals(current.getService())) {
                scheduler.cancel(job.getId());
            }
        }
        if (!found) return true;
        // JobScheduler can silently drop a cancellation on binder failure.
        jobs = scheduler.getAllPendingJobs();
        if (jobs == null) return false;
        for (JobInfo job : jobs) {
            if (target.equals(job.getService())) return false;
        }
        return true;
    }
}
