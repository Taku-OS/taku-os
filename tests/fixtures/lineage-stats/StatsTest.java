// SPDX-License-Identifier: Apache-2.0
package org.lineageos.lineageparts.lineagestats;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// In-memory Android stand-ins. Each Context represents a separate user's
// device-protected preferences, secure settings and UID-scoped job list.
class Context {
    int value = 1, writes, launches, alarms;
    boolean failWrite, dropWrite;
    final SharedPreferences prefs = new SharedPreferences();
    final JobScheduler scheduler = new JobScheduler();
    Context getContentResolver() { return this; }
    String getPackageName() { return "org.lineageos.lineageparts"; }
    <T> T getSystemService(Class<T> cls) {
        return cls.cast(cls == JobScheduler.class ? scheduler : new AlarmManager(this));
    }
    void startServiceAsUser(Intent intent, int user) { launches++; }
}
class LineageSettings {
    static class Secure {
        static final String STATS_COLLECTION = "stats_collection";
        static int getInt(Context c, String key, int def) {
            assert key.equals(STATS_COLLECTION);
            return c.value < 0 ? def : c.value;
        }
        static boolean putInt(Context c, String key, int value) {
            assert key.equals(STATS_COLLECTION);
            c.writes++;
            if (c.failWrite) return false;
            if (!c.dropWrite) c.value = value;
            return true;
        }
    }
}
class AnonymousStats {
    static final String ANONYMOUS_OPT_IN = "pref_anonymous_opt_in";
    static final String ANONYMOUS_LAST_CHECKED = "pref_anonymous_checked_in";
    static SharedPreferences getPreferences(Context c) { return c.prefs; }
}
class SharedPreferences {
    final Map<String, Boolean> flags = new HashMap<>();
    long last;
    boolean contains(String key) { return flags.containsKey(key); }
    boolean getBoolean(String key, boolean def) { return flags.getOrDefault(key, def); }
    long getLong(String key, long def) { return last; }
    SharedPreferences edit() { return this; }
    SharedPreferences remove(String key) { flags.remove(key); return this; }
    SharedPreferences putBoolean(String key, boolean value) { flags.put(key, value); return this; }
    boolean commit() { return true; }
}
record ComponentName(String pkg, String name) {
    ComponentName(Context c, Class<?> cls) { this(c.getPackageName(), cls.getName()); }
}
record JobInfo(int id, ComponentName service) {
    int getId() { return id; }
    ComponentName getService() { return service; }
}
class JobScheduler {
    final List<JobInfo> jobs = new ArrayList<>();
    boolean unavailable, dropCancel;
    JobInfo replacement;
    List<JobInfo> getAllPendingJobs() {
        if (unavailable) return null;
        List<JobInfo> snapshot = List.copyOf(jobs);
        if (replacement != null) {
            jobs.removeIf(job -> job.id() == replacement.id());
            jobs.add(replacement);
            replacement = null;
        }
        return snapshot;
    }
    JobInfo getPendingJob(int id) {
        return jobs.stream().filter(job -> job.id() == id).findFirst().orElse(null);
    }
    void cancel(int id) { if (!dropCancel) jobs.removeIf(job -> job.id() == id); }
}
class AlarmManager {
    static final int RTC_WAKEUP = 0;
    final Context context;
    AlarmManager(Context c) { context = c; }
    void set(int type, long when, PendingIntent intent) { context.alarms++; }
}
class PendingIntent {
    static final int FLAG_IMMUTABLE = 1;
    static PendingIntent getBroadcast(Context c, int id, Intent i, int flags) { return new PendingIntent(); }
}
abstract class BroadcastReceiver { public abstract void onReceive(Context c, Intent i); }
class Intent {
    static final String ACTION_BOOT_COMPLETED = "boot";
    static final String ACTION_LOCKED_BOOT_COMPLETED = "locked";
    String action;
    Intent() {}
    Intent(String action) { this.action = action; }
    String getAction() { return action; }
    boolean getBooleanExtra(String key, boolean def) { return true; }
    void setClass(Context c, Class<?> cls) {}
}
class UserHandle { static final int SYSTEM = 0; }
class Log {
    static void d(String tag, String msg) {}
    static void w(String tag, String msg) {}
    static void w(String tag, String msg, Throwable error) {}
}
class ReportingService {}
record JobParameters(String getJobNamespace) {}

// The harness compiles LineageParts' actual onStartJob against this base.
// Dispatch is counted synchronously. No network code or worker thread runs.
class JobService extends Context {
    static final String TAG = "StatsTest";
    static final boolean DEBUG = false;
    final Map<JobParameters, StatsUploadTask> mCurrentJobs = new HashMap<>();
    int dispatches;
    class StatsUploadTask {
        StatsUploadTask(JobParameters params) {}
        void execute() { dispatches++; }
    }
}

public class StatsTest {
    static void send(Context c, String action) {
        new ReportingServiceManager().onReceive(c, new Intent(action));
    }

    public static void main(String[] args) {
        StatsUploadJobService old = new StatsUploadJobService();
        JobParameters legacy = new JobParameters(null);
        JobParameters fresh = new JobParameters("org.lineageos.lineageparts.lineagestats");
        if (args[0].equals("upstream")) {
            assert old.onStartJob(legacy) && old.dispatches == 1;
            send(old, Intent.ACTION_BOOT_COMPLETED);
            assert old.value == 1 && old.launches == 1;
            return;
        }
        ComponentName uploader = new ComponentName(old, StatsUploadJobService.class);
        JobInfo otherService = new JobInfo(2, new ComponentName(old, ReportingService.class));
        JobInfo otherPackage = new JobInfo(3, new ComponentName("other", uploader.name()));
        old.scheduler.jobs.addAll(List.of(new JobInfo(1, uploader), otherService,
                otherPackage, new JobInfo(999, uploader)));
        old.prefs.flags.put(AnonymousStats.ANONYMOUS_OPT_IN, true);
        old.prefs.last = System.currentTimeMillis();

        // An OTA may restore a job or deliver the forced trigger before either boot broadcast.
        assert !old.onStartJob(legacy) && !old.onStartJob(fresh);
        assert !Utilities.isStatsCollectionEnabled(old) : "old 1 enabled before migration";
        send(old, ReportingServiceManager.ACTION_LAUNCH_SERVICE);
        assert old.launches == 0;
        send(old, Intent.ACTION_LOCKED_BOOT_COMPLETED);
        assert old.value == 0 && !old.prefs.contains(AnonymousStats.ANONYMOUS_OPT_IN);
        assert old.scheduler.jobs.equals(List.of(otherService, otherPackage));
        send(old, Intent.ACTION_BOOT_COMPLETED);
        send(old, ReportingServiceManager.ACTION_LAUNCH_SERVICE);
        assert old.writes == 1 && old.alarms == 0 && old.launches == 0;
        assert !old.onStartJob(fresh) && old.dispatches == 0;

        // A deliberate later opt-in survives both broadcasts. No other value opts in.
        old.value = 1;
        send(old, Intent.ACTION_LOCKED_BOOT_COMPLETED);
        send(old, Intent.ACTION_BOOT_COMPLETED);
        assert old.writes == 1 && old.value == 1 && old.alarms == 1;
        assert !old.onStartJob(legacy) && !old.onStartJob(new JobParameters("other"));
        assert old.onStartJob(fresh) && old.dispatches == 1;
        for (int invalid : new int[]{-1, 0, 2}) {
            old.value = invalid;
            assert !Utilities.isStatsCollectionEnabled(old);
        }

        for (int initial : new int[]{0, 1, -1}) {
            Context c = new Context();
            c.value = initial;
            c.prefs.flags.put(AnonymousStats.ANONYMOUS_OPT_IN, true);
            send(c, Intent.ACTION_BOOT_COMPLETED);
            send(c, Intent.ACTION_BOOT_COMPLETED);
            assert c.value == 0 && c.writes == (initial == 0 ? 0 : 1);
            assert c.launches == 0 && c.alarms == 0;
        }

        // Another system service can reuse an ID after the scheduler snapshot.
        Context reused = new Context();
        reused.scheduler.jobs.add(new JobInfo(2, uploader));
        reused.scheduler.replacement = otherService;
        send(reused, Intent.ACTION_BOOT_COMPLETED);
        assert reused.scheduler.jobs.equals(List.of(otherService)) : "cancelled a reassigned ID";

        for (int mode = 0; mode < 4; mode++) {
            Context c = new Context();
            c.scheduler.jobs.add(new JobInfo(7, uploader));
            c.failWrite = mode == 0;
            c.dropWrite = mode == 1;
            c.scheduler.unavailable = mode == 2;
            c.scheduler.dropCancel = mode == 3;
            send(c, Intent.ACTION_LOCKED_BOOT_COMPLETED);
            c.value = 1;
            assert !Utilities.isStatsCollectionEnabled(c) : "premature marker " + mode;
            c.failWrite = c.dropWrite = c.scheduler.unavailable = c.scheduler.dropCancel = false;
            send(c, Intent.ACTION_BOOT_COMPLETED);
            assert c.value == 0 && c.scheduler.jobs.isEmpty() && c.launches == 0;
        }
    }
}
