package org.agentos.assistant;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.UserManager;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/** Android monitors network availability only while a durable checkout claim is pending. */
public final class DiningBookingRecoveryJob extends JobService {
    private static final int CONNECTED = 0x44494e;
    private static final int SETTLE = 0x44494f;
    private static final String WAKE_AT = "wakeAt";
    private static final long DEFAULT_NETWORK_RECHECK_MS = 30_000;
    private static long networkThrottleUntil;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Integer, Run> RUNNING = new HashMap<>();

    private static final class Run {
        final JobParameters params;
        volatile boolean stopped;

        Run(JobParameters params) {
            this.params = params;
        }
    }

    private static synchronized Run begin(JobParameters params) {
        if (RUNNING.containsKey(params.getJobId())) return null;
        Run run = new Run(params);
        RUNNING.put(params.getJobId(), run);
        return run;
    }

    @Override public boolean onStartJob(JobParameters params) {
        Run run = begin(params);
        if (run == null) return false;
        DiningPollBooking.execute(() -> {
            try {
                UserManager users = getSystemService(UserManager.class);
                if (!run.stopped && users != null && users.isUserUnlocked()) {
                    boolean check = params.getJobId() == CONNECTED;
                    Network expected = check ? params.getNetwork() : null;
                    boolean defaultReady = expected != null && expected.equals(validatedDefault(this));
                    if (check && !defaultReady) deferNetwork();
                    DiningBookingRecovery.run(this, check && defaultReady,
                            () -> !run.stopped && expected != null && expected.equals(validatedDefault(this)));
                }
            } catch (Exception unavailable) {
                android.util.Log.w("TakuDining", "Booking recovery job deferred");
            } finally {
                MAIN.post(() -> finish(run));
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        synchronized (DiningBookingRecoveryJob.class) {
            Run run = RUNNING.get(params.getJobId());
            if (run != null) run.stopped = true;
        }
        // The durable ledger decides when and whether this one-shot job can run again.
        return false;
    }

    private void finish(Run run) {
        int id = run.params.getJobId();
        synchronized (DiningBookingRecoveryJob.class) {
            if (!run.stopped) jobFinished(run.params, false);
            RUNNING.remove(id);
        }
        DiningPollBooking.execute(() -> DiningPollBooking.refreshRecoveryJobs(this, id));
    }

    private static synchronized void deferNetwork() {
        networkThrottleUntil = System.currentTimeMillis() + DEFAULT_NETWORK_RECHECK_MS;
    }

    private static Network validatedDefault(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return null;
        Network network = manager.getActiveNetwork();
        if (network == null) return null;
        NetworkCapabilities caps = manager.getNetworkCapabilities(network);
        return caps != null
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ? network
                : null;
    }

    static synchronized void update(Context context, JSONObject ledger, int finished) {
        try {
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            if (scheduler == null) return;
            DiningBookingRecovery.Wakeup wakeup = DiningBookingRecovery.wakeup(ledger);
            schedule(context, scheduler, CONNECTED,
                    Math.max(wakeup.connectedAt(), networkThrottleUntil), finished == CONNECTED);
            schedule(context, scheduler, SETTLE, wakeup.settleAt(), finished == SETTLE);
        } catch (Exception unavailable) {
            android.util.Log.w("TakuDining", "Could not update booking recovery scheduling");
        }
    }

    private static void schedule(
            Context context, JobScheduler scheduler, int id, long wakeAt, boolean finished) {
        if (RUNNING.containsKey(id)) return;
        JobInfo previous = scheduler.getPendingJob(id);
        if (wakeAt == Long.MAX_VALUE) {
            if (previous != null) scheduler.cancel(id);
            return;
        }
        if (!finished && previous != null && previous.getExtras().getLong(WAKE_AT) == wakeAt) return;
        PersistableBundle extras = new PersistableBundle();
        extras.putLong(WAKE_AT, wakeAt);
        JobInfo.Builder job =
                new JobInfo.Builder(id, new ComponentName(context, DiningBookingRecoveryJob.class))
                        .setPersisted(true)
                        .setMinimumLatency(Math.max(1_000, wakeAt - System.currentTimeMillis()))
                        .setExtras(extras);
        if (id == CONNECTED)
            job.setRequiredNetwork(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build());
        if (scheduler.schedule(job.build()) != JobScheduler.RESULT_SUCCESS)
            android.util.Log.w("TakuDining", "Booking recovery job unavailable");
    }
}
