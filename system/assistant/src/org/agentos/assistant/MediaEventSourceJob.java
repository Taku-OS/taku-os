package org.agentos.assistant;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.UserManager;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.MediaStore;
import android.util.Log;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.agentos.lab.SensitiveAppPolicy;
import org.json.JSONObject;

/**
 * The `album_photo`, `screenshot`, `file_download` and `missed_call` proactive event sources. A JobScheduler
 * content-trigger job observes {@code MediaStore.Images}, {@code MediaStore.Downloads} and
 * {@code CallLog.Calls} (the platform registers the ContentObserver, so no Assistant process has to stay
 * resident); each run reads only rows newer than the last one handled and reschedules itself.
 *
 * <p>Rows still being written ({@code IS_PENDING}) hold the watermark back, so a screenshot or download
 * is reported once, after it is complete. The first run after install only records where each collection
 * ends. Reported fields are metadata only; image and file contents are never opened here.
 */
public final class MediaEventSourceJob extends JobService {
    static final int JOB_ID = 0x45564e54;
    private static final int MEDIA_RETRY_JOB_ID = 0x45564e55;
    private static final long QUERY_RETRY_MS = 60_000;
    private static final int MAX_PHOTOS_PER_SCAN = 24;
    private static final ExecutorService SCANS = Executors.newSingleThreadExecutor(worker -> {
        Thread thread = new Thread(worker, "media-events");
        thread.setDaemon(true);
        return thread;
    });
    static final String PHOTOS = "album_photos", SHOTS = "screenshots", DOWNLOADS = "downloads", CALLS = "missed_calls";
    private static final String[] IMAGE = {
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.OWNER_PACKAGE_NAME,
            MediaStore.Images.Media.IS_PENDING};
    private static final String[] DOWNLOAD = {
            MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.MIME_TYPE, MediaStore.Downloads.SIZE,
            MediaStore.Downloads.RELATIVE_PATH, MediaStore.Downloads.DATE_ADDED, MediaStore.Downloads.OWNER_PACKAGE_NAME,
            MediaStore.Downloads.IS_PENDING};
    private static final String[] CALL = {
            CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE, CallLog.Calls.NUMBER_PRESENTATION};
    /** Screenshot file names that carry the captured app's label after the timestamp (some device builds add it). */
    private static final Pattern LABELED = Pattern.compile("Screenshot_\\d{8}[-_]\\d{6}(?:-\\d+)?_(.+)\\.(?:png|jpe?g|webp)", Pattern.CASE_INSENSITIVE);

    static void schedule(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (jobs == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, MediaEventSourceJob.class))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(MediaStore.Downloads.EXTERNAL_CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .addTriggerContentUri(new JobInfo.TriggerContentUri(CallLog.Calls.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
                .setTriggerContentUpdateDelay(1_000).setTriggerContentMaxDelay(10_000).build();
        schedule(jobs, job);
    }

    private static void scheduleMediaRetry(Context context, long retryAt) {
        if (retryAt == MediaImageRows.NO_RETRY) return;
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        if (jobs == null) return;
        long delay = Math.max(0, retryAt - System.currentTimeMillis());
        JobInfo job = new JobInfo.Builder(MEDIA_RETRY_JOB_ID, new ComponentName(context, MediaEventSourceJob.class))
                .setPersisted(true).setMinimumLatency(delay).setOverrideDeadline(delay + 5_000).build();
        schedule(jobs, job);
    }

    private static void schedule(JobScheduler jobs, JobInfo job) {
        try {
            if (jobs.schedule(job) != JobScheduler.RESULT_SUCCESS)
                Log.w(DeviceEventSources.TAG, "Media event job not scheduled: " + job.getId());
        } catch (RuntimeException refused) {
            Log.w(DeviceEventSources.TAG, "Media event job not scheduled: " + job.getId(), refused);
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        Context app = getApplicationContext();
        boolean retry = params.getJobId() == MEDIA_RETRY_JOB_ID;
        SCANS.execute(() -> {
            long retryAt = MediaImageRows.NO_RETRY;
            try {
                UserManager users = app.getSystemService(UserManager.class);
                if (users != null && !users.isUserUnlocked()) {
                    if (retry) retryAt = System.currentTimeMillis() + QUERY_RETRY_MS;
                } else {
                    retryAt = Math.min(images(app, false), downloads(app));
                    if (!retry) missedCalls(app);
                    retryAt = Math.min(retryAt, images(app, true));
                }
            }
            catch (Exception failure) { Log.w(DeviceEventSources.TAG, "Media event scan failed", failure); }
            finally {
                jobFinished(params, false);
                // A content-trigger job fires once; arm it again for the next change.
                if (!retry) schedule(app);
                scheduleMediaRetry(app, retryAt);
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return params.getJobId() == MEDIA_RETRY_JOB_ID;
    }

    private static long images(Context context, boolean photos) {
        String collection = photos ? PHOTOS : SHOTS;
        long mark = DeviceEventSources.watermark(context, collection);
        Uri uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        if (mark < 0) {
            DeviceEventSources.setWatermark(context, collection, lastId(context, uri, MediaStore.Images.Media._ID));
            return MediaImageRows.NO_RETRY;
        }
        MediaImageRows.Scan scan = new MediaImageRows.Scan(mark, MediaImageRows.PENDING_IMAGE_SECONDS);
        Boolean enabled = photos ? null : Boolean.TRUE;
        // MediaStore hides pending rows by default. Include them explicitly, otherwise a newer finished
        // row can advance the watermark past an unfinished camera photo that later becomes visible.
        try (Cursor row = context.getContentResolver().query(uri, IMAGE, after(mark, MediaStore.Images.Media._ID), null)) {
            if (row == null) return System.currentTimeMillis() + QUERY_RETRY_MS;
            int sent = 0;
            while (row.moveToNext()) {
                String path = DeviceEventSources.text(row, 2);
                if (enabled == null && !MediaImageRows.screenshot(path))
                    enabled = DeviceEventSources.albumPhotoEnabled();
                if (Boolean.FALSE.equals(enabled)) {
                    scan.watermark = row.getLong(0);
                    continue;
                }
                long previous = scan.watermark;
                MediaImageRows.Decision decision = scan.visitImage(row.getLong(0), row.getInt(9) != 0,
                        row.getLong(4), System.currentTimeMillis() / 1000, path, photos);
                if (decision == MediaImageRows.Decision.HOLD) break;
                if (decision == MediaImageRows.Decision.SKIP) continue;
                String name = DeviceEventSources.text(row, 1);
                long taken = row.isNull(3) ? row.getLong(4) * 1000 : row.getLong(3);
                JSONObject fields = new JSONObject().put("mediaId", scan.watermark).put("displayName", name).put("relativePath", path).put("takenAt", taken)
                        .put("width", row.getInt(5)).put("height", row.getInt(6)).put("sizeBytes", row.getLong(7)).put("ownerPackage", DeviceEventSources.text(row, 8));
                Matcher labeled = LABELED.matcher(name);
                if (!photos && labeled.matches()) {
                    String label = labeled.group(1);
                    fields.put("appLabel", label);
                    String pkg = packageForLabel(context, label);
                    if (!pkg.isEmpty()) fields.put("appPackage", pkg);
                }
                boolean delivered = DeviceEventSources.publish(photos ? "album_photo" : "screenshot", fields);
                if (photos && !delivered) {
                    scan.watermark = previous;
                    scan.retryAt = System.currentTimeMillis() + QUERY_RETRY_MS;
                    break;
                }
                if (photos && ++sent == MAX_PHOTOS_PER_SCAN) {
                    scan.retryAt = System.currentTimeMillis() + QUERY_RETRY_MS;
                    break;
                }
            }
        } catch (Exception unavailable) {
            Log.w(DeviceEventSources.TAG, "Images unavailable: " + unavailable.getMessage());
            scan.retryAt = Math.min(scan.retryAt, System.currentTimeMillis() + QUERY_RETRY_MS);
        }
        if (scan.watermark != mark) DeviceEventSources.setWatermark(context, collection, scan.watermark);
        return scan.retryAt;
    }

    private static Bundle after(long mark, String idColumn) {
        Bundle query = new Bundle();
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, idColumn + ">?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{Long.toString(mark)});
        query.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, idColumn + " ASC");
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        return query;
    }

    private static long downloads(Context context) {
        long mark = DeviceEventSources.watermark(context, DOWNLOADS);
        Uri uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        if (mark < 0) {
            DeviceEventSources.setWatermark(context, DOWNLOADS, lastId(context, uri, MediaStore.Downloads._ID));
            return MediaImageRows.NO_RETRY;
        }
        MediaImageRows.Scan scan = new MediaImageRows.Scan(mark, MediaImageRows.PENDING_DOWNLOAD_SECONDS);
        try (Cursor row = context.getContentResolver().query(uri, DOWNLOAD, after(mark, MediaStore.Downloads._ID), null)) {
            if (row == null) return System.currentTimeMillis() + QUERY_RETRY_MS;
            while (row.moveToNext()) {
                MediaImageRows.Decision decision = scan.visit(row.getLong(0), row.getInt(7) != 0, row.getLong(5),
                        System.currentTimeMillis() / 1000);
                if (decision == MediaImageRows.Decision.HOLD) break;
                if (decision == MediaImageRows.Decision.SKIP) continue;
                DeviceEventSources.publish("file_download", new JSONObject().put("mediaId", scan.watermark).put("displayName", DeviceEventSources.text(row, 1))
                        .put("mimeType", DeviceEventSources.text(row, 2)).put("sizeBytes", row.getLong(3)).put("relativePath", DeviceEventSources.text(row, 4))
                        .put("addedAt", row.getLong(5) * 1000).put("ownerPackage", DeviceEventSources.text(row, 6)));
            }
        } catch (Exception unavailable) {
            Log.w(DeviceEventSources.TAG, "Downloads unavailable: " + unavailable.getMessage());
            scan.retryAt = System.currentTimeMillis() + QUERY_RETRY_MS;
        }
        if (scan.watermark != mark) DeviceEventSources.setWatermark(context, DOWNLOADS, scan.watermark);
        return scan.retryAt;
    }

    private static void missedCalls(Context context) {
        long mark = DeviceEventSources.watermark(context, CALLS);
        Uri uri = CallLog.Calls.CONTENT_URI;
        if (mark < 0) { DeviceEventSources.setWatermark(context, CALLS, lastId(context, uri, CallLog.Calls._ID)); return; }
        long handled = mark;
        try (Cursor row = context.getContentResolver().query(uri, CALL, CallLog.Calls._ID + ">? AND " + CallLog.Calls.TYPE + "=?",
                new String[]{Long.toString(mark), Integer.toString(CallLog.Calls.MISSED_TYPE)}, CallLog.Calls._ID + " ASC")) {
            while (row != null && row.moveToNext()) {
                handled = row.getLong(0);
                String number = DeviceEventSources.text(row, 1);
                int presentation = row.getInt(4);
                String name = DeviceEventSources.text(row, 2);
                if (name.isBlank() && presentation == CallLog.Calls.PRESENTATION_ALLOWED) name = DeviceEventSources.contactName(context, number);
                DeviceEventSources.publish("missed_call", new JSONObject().put("callId", handled).put("number", number)
                        .put("contactName", name).put("contactKnown", !name.isBlank()).put("at", row.getLong(3))
                        .put("presentation", presentation == CallLog.Calls.PRESENTATION_ALLOWED ? "allowed"
                                : presentation == CallLog.Calls.PRESENTATION_RESTRICTED ? "restricted"
                                : presentation == CallLog.Calls.PRESENTATION_PAYPHONE ? "payphone" : "unknown"));
            }
        } catch (Exception unavailable) {
            Log.w(DeviceEventSources.TAG, "Call log unavailable: " + unavailable.getMessage());
        }
        if (handled != mark) DeviceEventSources.setWatermark(context, CALLS, handled);
    }

    private static long lastId(Context context, Uri uri, String idColumn) {
        try (Cursor row = context.getContentResolver().query(uri, new String[]{idColumn}, null, null, idColumn + " DESC")) {
            if (row != null && row.moveToFirst()) return row.getLong(0);
        } catch (Exception unavailable) {
            Log.w(DeviceEventSources.TAG, "Collection unavailable: " + unavailable.getMessage());
        }
        return 0;
    }

    /**
     * The installed package whose label is {@code label}, among Taku's own and the sensitive packages only:
     * that is all the task service needs to skip the screenshot. Other apps stay unnamed.
     */
    private static String packageForLabel(Context context, String label) {
        PackageManager pm = context.getPackageManager();
        try {
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            for (ApplicationInfo app : apps) {
                String pkg = app.packageName;
                boolean relevant = SensitiveAppPolicy.isSensitivePackage(pkg) || pkg.startsWith("org.agentos.") || pkg.startsWith("org.taku.");
                if (relevant && label.equalsIgnoreCase(String.valueOf(pm.getApplicationLabel(app)))) return pkg;
            }
        } catch (Exception unavailable) {
            Log.w(DeviceEventSources.TAG, "Package labels unavailable: " + unavailable.getMessage());
        }
        return "";
    }
}
