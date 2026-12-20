package org.agentos.assistant;

import android.app.job.*;
import android.content.*;
import android.os.PersistableBundle;
import android.provider.CalendarContract;
import java.util.concurrent.*;

/** One platform-owned observer; serialized calendar scans run independently of departure routing. */
public final class CalendarChangeObserverJob extends JobService {
    static final int OBSERVE = 0x43414c43, SCAN = 0x43414c44, DEPARTURE = 0x43414c45;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService ROUTES = Executors.newSingleThreadExecutor();
    static void arm(Context c) {
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        if (jobs == null) return;
        if (jobs.schedule(new JobInfo.Builder(OBSERVE, new ComponentName(c, CalendarChangeObserverJob.class))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(CalendarContract.Events.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(CalendarContract.Instances.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(CalendarContract.Attendees.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(CalendarContract.Calendars.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .setTriggerContentUpdateDelay(1000).setTriggerContentMaxDelay(3000).build()) != JobScheduler.RESULT_SUCCESS)
            android.util.Log.w(DepartureCoordinator.TAG, "DEPARTURE_OBSERVER_SCHEDULE_FAILED");
    }
    static void request(Context c, String reason) {
        request(c, SCAN, reason);
    }
    private static void request(Context c, int id, String reason) {
        JobScheduler jobs = c.getSystemService(JobScheduler.class); if (jobs == null) return;
        PersistableBundle extras = new PersistableBundle(); extras.putString("reason", reason);
        jobs.schedule(new JobInfo.Builder(id, new ComponentName(c, CalendarChangeObserverJob.class))
                .setMinimumLatency(1).setOverrideDeadline(1000).setExtras(extras).build());
    }
    @Override public boolean onStartJob(JobParameters params) {
        Context c = getApplicationContext();
        String reason = params.getJobId() == OBSERVE ? "content_change" : params.getExtras().getString("reason", "job");
        if (params.getJobId() == OBSERVE) {
            // Keep observing while network requests run, and retain the scan in a separate scheduled job.
            jobFinished(params, false); arm(c); request(c, reason); return false;
        }
        if (params.getJobId() == DEPARTURE) {
            ROUTES.execute(() -> {
                try { DepartureCoordinator.scan(c, reason); }
                finally { jobFinished(params, false); }
            });
            return true;
        }
        WORKER.execute(() -> {
            boolean retry = false;
            try {
                if (!c.getSystemService(android.os.UserManager.class).isUserUnlocked()) return;
                // Independent of potentially slow departure geocoding/routing and its configuration.
                try { CalendarEventSource.scan(c); }
                catch (RuntimeException failure) { android.util.Log.w(DepartureCoordinator.TAG, "CalendarEventSource scan failed", failure); }
                retry = CalendarChangeEventPublisher.scan(c, reason);
                request(c, DEPARTURE, reason);
            } finally { jobFinished(params, retry); }
        });
        return true;
    }
    @Override public boolean onStopJob(JobParameters params) { return true; }
}
