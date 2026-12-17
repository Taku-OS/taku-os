package org.agentos.assistant;

import android.app.job.*;
import android.content.*;
import android.os.PersistableBundle;
import android.provider.CalendarContract;
import java.util.concurrent.*;

/** Platform-owned ContentObserver, rearmed before network work; scanning and delivery are serialized. */
public final class CalendarChangeObserverJob extends JobService {
    static final int OBSERVE = 0x43414c43, SCAN = 0x43414c44;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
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
        JobScheduler jobs = c.getSystemService(JobScheduler.class); if (jobs == null) return;
        PersistableBundle extras = new PersistableBundle(); extras.putString("reason", reason);
        jobs.schedule(new JobInfo.Builder(SCAN, new ComponentName(c, CalendarChangeObserverJob.class))
                .setMinimumLatency(1).setOverrideDeadline(1000).setExtras(extras).build());
    }
    @Override public boolean onStartJob(JobParameters params) {
        Context c = getApplicationContext();
        String reason = params.getJobId() == OBSERVE ? "content_change" : params.getExtras().getString("reason", "job");
        if (params.getJobId() == OBSERVE) {
            // Keep observing while network requests run, and retain the scan in a separate scheduled job.
            jobFinished(params, false); arm(c); request(c, reason); return false;
        }
        WORKER.execute(() -> {
            try { DepartureCoordinator.scan(c, reason); CalendarEventSource.scan(c); }
            finally { jobFinished(params, false); }
        });
        return true;
    }
    @Override public boolean onStopJob(JobParameters params) { return true; }
}
