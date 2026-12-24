package org.agentos.assistant;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shared Recordings/ library and one bounded microphone session per Assistant process. */
final class RecorderStore {
    private static final Uri COLLECTION = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
    private static final String[] COLUMNS = {"_id", "title", "_display_name", "relative_path", "mime_type",
            "duration", "_size", "date_added", "date_modified", "is_trashed", "is_pending"};
    private static final Map<String, Set<String>> FIELDS = Map.of("status", Set.of(),
            "list", Set.of("query", "includeTrashed", "limit", "offset"), "get", Set.of("recordingId"),
            "resolve_item", Set.of("recordingId"), "start", Set.of("title", "maxDurationSeconds", "confirmation"),
            "stop", Set.of("sessionId"), "trash", Set.of("recordingId"), "restore", Set.of("recordingId"));
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(work -> {
        Thread thread = new Thread(work, "voice-recorder-deadline"); thread.setDaemon(true); return thread;
    });
    private static Session active;
    private static final class Session {
        final RecorderLogic.ActiveSession info;
        final File file;
        final long startedElapsedMs = SystemClock.elapsedRealtime();
        RecorderCapture capture;
        VoiceRecorderService host;
        ScheduledFuture<?> deadline;
        Session(String title, int duration, File file) {
            info = new RecorderLogic.ActiveSession(UUID.randomUUID().toString(), title, System.currentTimeMillis(), duration);
            this.file = file;
        }
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        if (method == null || !FIELDS.containsKey(method)) throw new IllegalArgumentException("RECORDER_ACTION_UNSUPPORTED");
        for (var keys = input.keys(); keys.hasNext();) if (!FIELDS.get(method).contains(keys.next()))
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        return switch (method) {
            case "status" -> status(context);
            case "list" -> list(context.getContentResolver(), input);
            case "get", "resolve_item" -> item(get(context.getContentResolver(), recordingId(input)));
            case "start" -> start(context.getApplicationContext(), input);
            case "stop" -> stop(context.getApplicationContext(), text(input, "sessionId", null, 128, "INVALID_SESSION_ID"));
            case "trash", "restore" -> setTrashed(context.getContentResolver(), recordingId(input), method.equals("trash"));
            default -> throw new IllegalArgumentException("RECORDER_ACTION_UNSUPPORTED");
        };
    }

    private static JSONObject status(Context context) throws Exception {
        JSONObject session;
        synchronized (RecorderStore.class) { session = active == null ? null : session(active)
                .put("elapsedMs", Math.max(0, SystemClock.elapsedRealtime() - active.startedElapsedMs)); }
        int count = read(context.getContentResolver(), null, false).size();
        return new JSONObject().put("recording", session != null).put("activeSession", session == null ? JSONObject.NULL : session)
                .put("recordingsCount", count).put("micPermissionGranted", micGranted(context));
    }

    private static JSONObject list(ContentResolver resolver, JSONObject input) throws Exception {
        String query = text(input, "query", "", 256, "INVALID_QUERY");
        boolean includeTrashed = NativeAppAccess.flag(input, "includeTrashed");
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        RecorderLogic.Page page = RecorderLogic.filterAndPage(read(resolver, null, includeTrashed), query, includeTrashed, limit, offset);
        JSONArray items = new JSONArray();
        for (RecorderLogic.Recording row : page.items()) items.put(item(row));
        return new JSONObject().put("items", items).put("total", page.total())
                .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset());
    }

    private static List<RecorderLogic.Recording> read(ContentResolver resolver, Long id, boolean includeTrashed) {
        Bundle args = new Bundle();
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "is_pending=0" + (includeTrashed ? "" : " AND is_trashed=0")
                + (id == null ? "" : " AND _id=?"));
        if (id != null) args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{Long.toString(id)});
        if (includeTrashed) args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        List<RecorderLogic.Recording> rows = new ArrayList<>();
        try (Cursor cursor = resolver.query(COLLECTION, COLUMNS, args, null)) {
            if (cursor == null) throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
            while (cursor.moveToNext()) {
                if (cursor.getInt(10) != 0 || !includeTrashed && cursor.getInt(9) != 0
                        || !RecorderLogic.isRecordingPath(cursor.getString(3))) continue;
                rows.add(new RecorderLogic.Recording(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                        cursor.getString(3), cursor.getString(4), cursor.getLong(5), cursor.getLong(6),
                        cursor.getLong(7) * 1000L, cursor.getLong(8) * 1000L, cursor.getInt(9) != 0));
            }
        }
        return rows;
    }
    private static RecorderLogic.Recording get(ContentResolver resolver, long id) {
        List<RecorderLogic.Recording> rows = read(resolver, id, true);
        if (rows.size() != 1 || rows.get(0).id() != id) throw new IllegalArgumentException("RECORDING_NOT_FOUND");
        return rows.get(0);
    }
    private static JSONObject item(RecorderLogic.Recording row) throws Exception {
        return new JSONObject().put("id", row.id()).put("title", row.title()).put("displayName", row.displayName())
                .put("relativePath", row.relativePath()).put("mimeType", row.mimeType()).put("durationMs", row.durationMs())
                .put("sizeBytes", row.sizeBytes()).put("dateAddedMs", row.dateAddedMs()).put("dateModifiedMs", row.dateModifiedMs())
                .put("isTrashed", row.isTrashed()).put("contentUri", ContentUris.withAppendedId(COLLECTION, row.id()).toString());
    }

    private static synchronized JSONObject start(Context context, JSONObject input) throws Exception {
        requireConfirmation(input); // A raw CLI call fails before any mic/service/filesystem access.
        if (!input.has("title") || !input.has("maxDurationSeconds")) {
            throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
        }
        String rawTitle = text(input, "title", null, 100, "INVALID_TITLE");
        long seconds = NativeAppAccess.integer(input.opt("maxDurationSeconds"), "INVALID_MAX_DURATION");
        if (seconds < 1 || seconds > 3600) throw new IllegalArgumentException("INVALID_MAX_DURATION");
        consumeConfirmation(input, rawTitle, (int) seconds);
        String title = RecorderLogic.sanitizeTitle(rawTitle);
        if (!micGranted(context)) throw new SecurityException("MICROPHONE_PERMISSION_DENIED");
        if (active != null) throw new IllegalStateException("RECORDING_ALREADY_ACTIVE");
        Session pending = new Session(title, (int) seconds, File.createTempFile("voice-memo-", ".m4a", context.getCacheDir()));
        active = pending;
        try {
            try { pending.host = VoiceRecorderService.acquire(context); }
            catch (Exception failure) { throw new IOException("RECORDER_SERVICE_UNAVAILABLE", failure); }
            pending.capture = new RecorderCapture(pending.file, RecorderLogic.MAX_BYTES, code -> finishAsync(context, pending));
            pending.capture.start();
            pending.deadline = TIMER.schedule(() -> finishExpected(context, pending), seconds, TimeUnit.SECONDS);
            return session(pending).put("recording", true);
        } catch (Exception failure) {
            active = null;
            cleanup(context, pending);
            throw failure;
        }
    }

    private static synchronized JSONObject stop(Context context, String sessionId) throws Exception {
        Session pending = active;
        if (pending == null) throw new IllegalStateException("NO_ACTIVE_RECORDING");
        if (sessionId != null && !sessionId.equals(pending.info.sessionId())) throw new IllegalArgumentException("RECORDING_SESSION_MISMATCH");
        if (pending.deadline != null) pending.deadline.cancel(false);
        try {
            pending.capture.stop();
            // Capture has ended; keep no microphone foreground host while publishing the file.
            VoiceRecorderService.release(context);
            JSONObject saved = publish(context, pending);
            return new JSONObject().put("stopped", true).put("sessionId", pending.info.sessionId()).put("recording", saved);
        } finally {
            active = null;
            cleanup(context, pending);
        }
    }

    private static void cleanup(Context context, Session pending) {
        if (pending.deadline != null) pending.deadline.cancel(false);
        if (pending.capture != null) pending.capture.release();
        try { VoiceRecorderService.release(context); }
        finally { if (pending.file.exists() && !pending.file.delete()) Log.w("TakuRecorder", "Could not remove recording cache file"); }
    }
    private static synchronized void finishExpected(Context context, Session pending) {
        if (active != pending) return;
        try { stop(context, pending.info.sessionId()); }
        catch (Exception failure) { Log.w("TakuRecorder", "Automatic recording stop failed: " + failure.getClass().getSimpleName()); }
    }
    private static void finishAsync(Context context, Session pending) {
        Thread worker = new Thread(() -> finishExpected(context, pending), "voice-recorder-finish");
        worker.setDaemon(true); worker.start();
    }
    static void stopFromNotification(Context context) {
        Context app = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            synchronized (RecorderStore.class) {
                if (active != null) finishExpected(app, active);
                else VoiceRecorderService.release(app);
            }
        }, "voice-recorder-notification");
        worker.setDaemon(true); worker.start();
    }
    static void hostDestroyed(VoiceRecorderService host) {
        Thread worker = new Thread(() -> {
            synchronized (RecorderStore.class) {
                if (active != null && active.host == host) finishExpected(host.getApplicationContext(), active);
            }
        }, "voice-recorder-host-destroyed");
        worker.setDaemon(true); worker.start();
    }

    private static JSONObject publish(Context context, Session pending) throws Exception {
        if (pending.file.length() <= 0 || pending.file.length() > RecorderLogic.MAX_BYTES) throw new IOException("RECORDER_SAVE_FAILED");
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Recordings/");
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, pending.info.title() + ".m4a");
        values.put(MediaStore.Audio.Media.TITLE, pending.info.title());
        values.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(COLLECTION, values);
        if (uri == null) throw new IOException("RECORDER_SAVE_FAILED");
        boolean published = false;
        try {
            try (FileInputStream source = new FileInputStream(pending.file); OutputStream target = resolver.openOutputStream(uri)) {
                if (target == null) throw new IOException("RECORDER_SAVE_FAILED");
                byte[] buffer = new byte[16384]; int count;
                while ((count = source.read(buffer)) != -1) target.write(buffer, 0, count);
            }
            ContentValues done = new ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, done, null, null) != 1) throw new IOException("RECORDER_SAVE_NOT_VERIFIED");
            RecorderLogic.Recording saved = get(resolver, ContentUris.parseId(uri));
            if (saved.sizeBytes() != pending.file.length() || saved.isTrashed() || !saved.relativePath().equals("Recordings/")
                    || !saved.mimeType().equals("audio/mp4")) throw new IOException("RECORDER_SAVE_NOT_VERIFIED");
            JSONObject result = item(saved);
            if (saved.durationMs() <= 0) {
                try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
                    metadata.setDataSource(context, uri);
                    long duration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                    if (duration <= 0) throw new IOException("RECORDER_SAVE_NOT_VERIFIED");
                    result.put("durationMs", duration);
                }
            }
            published = true;
            return result;
        } finally {
            if (!published) try { resolver.delete(uri, null, null); }
            catch (Exception failure) { Log.w("TakuRecorder", "Could not remove failed recording publication"); }
        }
    }

    private static JSONObject setTrashed(ContentResolver resolver, long id, boolean desired) throws Exception {
        RecorderLogic.Recording before = get(resolver, id);
        if (before.isTrashed() == desired) return new JSONObject().put("recording", item(before)).put("trashed", desired);
        ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.IS_TRASHED, desired ? 1 : 0);
        if (desired) values.put(MediaStore.MediaColumns.DATE_EXPIRES, System.currentTimeMillis() / 1000L + 30L * 86400L);
        else values.putNull(MediaStore.MediaColumns.DATE_EXPIRES);
        // Android 17 excludes trashed rows from updates unless explicitly matched here too.
        Bundle extras = new Bundle(); extras.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        if (resolver.update(ContentUris.withAppendedId(COLLECTION, id), values, extras) != 1)
            throw new IllegalStateException("RECORDER_UPDATE_NOT_VERIFIED");
        RecorderLogic.Recording after;
        try { after = get(resolver, id); }
        catch (RuntimeException unavailable) { throw new IllegalStateException("RECORDER_UPDATE_NOT_VERIFIED", unavailable); }
        if (after.isTrashed() != desired) throw new IllegalStateException("RECORDER_UPDATE_NOT_VERIFIED");
        return new JSONObject().put("recording", item(after)).put("trashed", desired);
    }
    private static JSONObject session(Session pending) throws Exception {
        return new JSONObject().put("sessionId", pending.info.sessionId()).put("title", pending.info.title())
                .put("startedAtMs", pending.info.startedAtMs()).put("maxDurationSeconds", pending.info.maxDurationSeconds());
    }
    static void requireConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null) throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
        for (String field : new String[]{"key", "threadId", "turnId", "voucher"}) {
            if (!(confirmation.opt(field) instanceof String value) || value.isEmpty()) {
                throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
            }
        }
    }

    static void consumeConfirmation(JSONObject input, String rawTitle, int maxDurationSeconds) {
        requireConfirmation(input);
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"),
                SensitiveActionConfirmation.recorderStartDecision(rawTitle, maxDurationSeconds),
                confirmation.optString("voucher"))) {
            throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
        }
    }

    private static boolean micGranted(Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }
    private static long recordingId(JSONObject input) {
        long id = NativeAppAccess.integer(input.opt("recordingId"), "INVALID_RECORDING_ID");
        if (id <= 0) throw new IllegalArgumentException("INVALID_RECORDING_ID");
        return id;
    }
    private static String text(JSONObject input, String key, String fallback, int max, String code) {
        if (!input.has(key)) return fallback;
        if (!(input.opt(key) instanceof String value) || value.length() > max) throw new IllegalArgumentException(code);
        return value;
    }
    private RecorderStore() {}
}
