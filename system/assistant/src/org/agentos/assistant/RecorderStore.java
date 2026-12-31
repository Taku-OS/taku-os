package org.agentos.assistant;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import android.util.Log;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shared Recordings/ library and one bounded microphone session per Assistant process. */
final class RecorderStore {
    private static final Uri COLLECTION = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
    private static final String[] COLUMNS = {"_id", "title", "_display_name", "relative_path", "mime_type",
            "duration", "_size", "date_added", "date_modified", "is_trashed", "is_pending"};
    private static final Map<String, Set<String>> FIELDS = Map.ofEntries(
            Map.entry("status", Set.of()), Map.entry("playback_status", Set.of()),
            Map.entry("play", Set.of("recordingId", "positionMs")), Map.entry("pause", Set.of()), Map.entry("stop_playback", Set.of()),
            Map.entry("list", Set.of("query", "includeTrashed", "limit", "offset")), Map.entry("get", Set.of("recordingId")),
            Map.entry("resolve_item", Set.of("recordingId")), Map.entry("start", Set.of("title", "maxDurationSeconds", "confirmation")),
            Map.entry("stop", Set.of("sessionId")), Map.entry("trash", Set.of("recordingId")), Map.entry("restore", Set.of("recordingId")));
    private static MediaPlayer player;
    private static RecorderLogic.Recording playingMemo;
    private static boolean paused;
    private static boolean startingCapture;
    private static final NativeProviderJobs PLAY = new NativeProviderJobs("RecorderPlay", 1, 1);
    private static Attempt preparing;

    private static final class Attempt {
        final long id, position;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        final CompletableFuture<Void> ready = new CompletableFuture<>(), sought = new CompletableFuture<>();
        Attempt(long id, long position) { this.id = id; this.position = position; }

        void await(CompletableFuture<Void> callback) throws IOException {
            try { callback.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("OPERATION_CANCELLED", interrupted);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                if (failure.getCause() instanceof IOException error) throw error;
                throw new IOException("RECORDER_PLAYBACK_FAILED", failure);
            }
        }

        void fail(String code) {
            IOException error = new IOException(code);
            ready.completeExceptionally(error);
            sought.completeExceptionally(error);
        }
    }

    static JSONObject call(Context context, String method, JSONObject input, int uid) throws Exception {
        if (NativeProviderJobs.handles(method)) return PLAY.call(uid, method, input, null, false, null);
        if (method == null || !FIELDS.containsKey(method)) throw new IllegalArgumentException("RECORDER_ACTION_UNSUPPORTED");
        for (var keys = input.keys(); keys.hasNext();) if (!FIELDS.get(method).contains(keys.next()))
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        return switch (method) {
            case "status" -> status(context, uid);
            case "list" -> MediaPlaybackQuery.read(uid, cancel -> list(context.getContentResolver(), input, cancel));
            case "playback_status" -> playbackStatus();
            case "play" -> play(context, input, uid);
            case "pause" -> pause();
            case "stop_playback" -> stopPlayback();
            case "get", "resolve_item" -> item(get(context.getContentResolver(), recordingId(input)));
            case "start" -> start(context.getApplicationContext(), input);
            case "stop" -> RecorderSessions.stop(context.getApplicationContext(), text(input, "sessionId", null, 128, "INVALID_SESSION_ID"));
            case "trash", "restore" -> setTrashed(context.getContentResolver(), recordingId(input), method.equals("trash"));
            default -> throw new IllegalArgumentException("RECORDER_ACTION_UNSUPPORTED");
        };
    }

    private static JSONObject status(Context context, int uid) throws Exception {
        JSONObject state = RecorderSessions.status(context).put("playback", playbackStatus()).put("micPermissionGranted", micGranted(context));
        // Status and cancellation must remain available during service startup or a stalled save.
        if (!state.isNull("activeSession") || !state.isNull("pendingSave")) return state.put("recordingsCount", JSONObject.NULL);
        return MediaPlaybackQuery.read(uid, cancel -> state.put("recordingsCount",
                recordings(context.getContentResolver(), cancel, false).count()));
    }

    private static MediaPlaybackQuery recordings(ContentResolver resolver, CancellationSignal cancel, boolean includeTrashed) {
        MediaPlaybackQuery query = new MediaPlaybackQuery(resolver, cancel, includeTrashed, "RECORDER_SOURCE_UNAVAILABLE");
        query.recordings();
        return query;
    }

    private static synchronized JSONObject playbackStatus() throws Exception {
        try {
            if (preparing != null) return new JSONObject().put("playing", false).put("paused", false)
                    .put("state", "preparing").put("recordingId", preparing.id)
                    .put("title", JSONObject.NULL).put("displayName", JSONObject.NULL)
                    .put("positionMs", 0L).put("durationMs", 0L);
            if (player != null && !paused && !player.isPlaying()) releasePlayback();
            return new JSONObject().put("playing", player != null && !paused && player.isPlaying())
                    .put("paused", player != null && paused).put("state", player == null ? "idle" : paused ? "paused" : "playing")
                    .put("recordingId", playingMemo == null ? JSONObject.NULL : playingMemo.id())
                    .put("title", playingMemo == null ? JSONObject.NULL : playingMemo.title())
                    .put("displayName", playingMemo == null ? JSONObject.NULL : playingMemo.displayName())
                    .put("positionMs", player == null ? 0L : (long) player.getCurrentPosition())
                    .put("durationMs", player == null ? 0L : (long) player.getDuration());
        } catch (IllegalStateException invalid) { releasePlayback(); throw new IOException("RECORDER_PLAYBACK_FAILED", invalid); }
    }

    private static synchronized JSONObject play(Context context, JSONObject input, int uid) throws Exception {
        if (startingCapture) throw new IllegalStateException("RECORDING_ALREADY_ACTIVE");
        if (preparing != null) throw new IllegalStateException("OPERATION_BUSY");
        long position = input.has("positionMs") ? NativeAppAccess.integer(input.opt("positionMs"), "INVALID_POSITION") : -1;
        if (input.has("positionMs") && position < 0) throw new IllegalArgumentException("INVALID_POSITION");
        boolean resume = !input.has("recordingId");
        if (resume && (player == null || !paused)) throw new IllegalStateException("NO_ACTIVE_PLAYBACK");
        Attempt attempt = new Attempt(resume ? playingMemo.id() : recordingId(input), position);
        // Reserve before returning the ticket so stop_playback also wins against a queued start.
        JSONObject ticket = PLAY.call(uid, "play", input, null, false, () -> prepare(context, attempt, resume));
        preparing = attempt;
        return ticket;
    }

    private static void checkAttempt(Attempt attempt) throws IOException {
        if (preparing != attempt) throw new IOException("OPERATION_CANCELLED");
        if (System.nanoTime() >= attempt.deadline) throw new IOException("RECORDER_PLAYBACK_FAILED");
    }

    private static JSONObject prepare(Context context, Attempt attempt, boolean resume) throws Exception {
        MediaPlayer candidate = null;
        try {
            if (!RecorderSessions.status(context).isNull("activeSession")) throw new IllegalStateException("RECORDING_ALREADY_ACTIVE");
            RecorderLogic.Recording memo = get(context.getContentResolver(), attempt.id);
            MediaPlayer retained;
            synchronized (RecorderStore.class) {
                checkAttempt(attempt);
                if (memo.isTrashed()) {
                    if (playingMemo != null && playingMemo.id() == memo.id()) clearPlayer();
                    throw new IllegalArgumentException("RECORDING_IS_TRASHED");
                }
                if (resume && (player == null || !paused)) throw new IllegalStateException("NO_ACTIVE_PLAYBACK");
                retained = player;
                player = null; playingMemo = null; paused = false;
            }
            if (!resume) release(retained);
            // Only this worker owns the candidate. Callbacks signal progress, never start playback.
            candidate = resume ? retained : new MediaPlayer();
            candidate.setOnCompletionListener(RecorderStore::finishPlayback);
            candidate.setOnErrorListener((broken, what, extra) -> {
                synchronized (RecorderStore.class) {
                    if (preparing == attempt) {
                        preparing = null;
                        attempt.fail("RECORDER_PLAYBACK_FAILED");
                    }
                    finishPlayback(broken);
                }
                return true;
            });
            if (!resume) {
                candidate.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                candidate.setDataSource(context, ContentUris.withAppendedId(COLLECTION, memo.id()));
                candidate.setOnPreparedListener(done -> attempt.ready.complete(null));
                candidate.prepareAsync();
                attempt.await(attempt.ready);
            }
            long duration = candidate.getDuration();
            if (duration <= 0) throw new IOException("RECORDER_PLAYBACK_FAILED");
            if (attempt.position > duration) throw new IllegalArgumentException("INVALID_POSITION");
            if (attempt.position >= 0) {
                candidate.setOnSeekCompleteListener(done -> attempt.sought.complete(null));
                candidate.seekTo(attempt.position, MediaPlayer.SEEK_CLOSEST);
                attempt.await(attempt.sought);
            }
            synchronized (RecorderStore.class) {
                checkAttempt(attempt);
                candidate.start();
                player = candidate; candidate = null; playingMemo = memo;
                preparing = null;
                return playbackStatus();
            }
        } catch (IllegalStateException failure) {
            if ("RECORDING_ALREADY_ACTIVE".equals(failure.getMessage()) || "NO_ACTIVE_PLAYBACK".equals(failure.getMessage())) throw failure;
            throw new IOException("RECORDER_PLAYBACK_FAILED", failure);
        } finally {
            synchronized (RecorderStore.class) { if (preparing == attempt) preparing = null; }
            release(candidate);
        }
    }

    private static synchronized JSONObject pause() throws Exception {
        if (preparing != null || player == null || paused || !player.isPlaying()) throw new IllegalStateException("NO_ACTIVE_PLAYBACK");
        try { player.pause(); paused = true; return playbackStatus(); }
        catch (RuntimeException failure) { releasePlayback(); throw new IOException("RECORDER_PLAYBACK_FAILED", failure); }
    }
    private static synchronized JSONObject stopPlayback() throws Exception {
        if (player == null && preparing == null) throw new IllegalStateException("NO_ACTIVE_PLAYBACK");
        releasePlayback();
        return playbackStatus().put("stopped", true);
    }
    private static synchronized void finishPlayback(MediaPlayer expected) {
        if (player == expected) clearPlayer();
    }
    private static void releasePlayback() {
        if (preparing != null) preparing.fail("OPERATION_CANCELLED");
        preparing = null;
        clearPlayer();
    }
    private static void clearPlayer() {
        MediaPlayer previous = player;
        player = null; playingMemo = null; paused = false;
        release(previous);
    }
    private static void release(MediaPlayer previous) {
        if (previous != null) {
            try { previous.setOnPreparedListener(null); previous.setOnCompletionListener(null); previous.setOnErrorListener(null); previous.setOnSeekCompleteListener(null); }
            catch (RuntimeException ignored) { }
            try { previous.release(); } catch (RuntimeException ignored) { Log.w("TakuRecorder", "Could not release playback"); }
        }
    }

    private static JSONObject list(ContentResolver resolver, JSONObject input, CancellationSignal cancel) throws Exception {
        String needle = text(input, "query", "", 256, "INVALID_QUERY");
        boolean includeTrashed = NativeAppAccess.flag(input, "includeTrashed");
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        MediaPlaybackQuery query = recordings(resolver, cancel, includeTrashed);
        query.contains(needle, "title", "_display_name", "relative_path");
        int total = query.count();
        JSONArray items = new JSONArray();
        if (offset < total) try (Cursor cursor = query.query(COLUMNS, "date_modified DESC, _id DESC", limit, offset)) {
            while (items.length() < limit && cursor.moveToNext()) {
                RecorderLogic.Recording row = row(cursor);
                if (!includeTrashed && row.isTrashed()) throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
                items.put(item(row));
            }
        }
        long next = (long) offset + items.length();
        return new JSONObject().put("items", items).put("total", total)
                .put("nextOffset", items.length() > 0 && next < total ? next : JSONObject.NULL);
    }

    private static RecorderLogic.Recording row(Cursor cursor) {
        if (cursor.getInt(10) != 0 || !RecorderLogic.isRecordingPath(cursor.getString(3)))
            throw new IllegalArgumentException("RECORDING_NOT_FOUND");
        return new RecorderLogic.Recording(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                cursor.getString(3), cursor.getString(4), cursor.getLong(5), cursor.getLong(6),
                cursor.getLong(7) * 1000L, cursor.getLong(8) * 1000L, cursor.getInt(9) != 0);
    }

    private static RecorderLogic.Recording get(ContentResolver resolver, long id) {
        MediaPlaybackQuery query = recordings(resolver, null, true);
        query.equal("_id", id);
        try (Cursor cursor = query.query(COLUMNS, null, 1, 0)) {
            if (!cursor.moveToNext() || cursor.getLong(0) != id) throw new IllegalArgumentException("RECORDING_NOT_FOUND");
            return row(cursor);
        }
    }
    private static JSONObject item(RecorderLogic.Recording row) throws Exception {
        return new JSONObject().put("id", row.id()).put("title", row.title()).put("displayName", row.displayName())
                .put("relativePath", row.relativePath()).put("mimeType", row.mimeType()).put("durationMs", row.durationMs())
                .put("sizeBytes", row.sizeBytes()).put("dateAddedMs", row.dateAddedMs()).put("dateModifiedMs", row.dateModifiedMs())
                .put("isTrashed", row.isTrashed()).put("contentUri", ContentUris.withAppendedId(COLLECTION, row.id()).toString());
    }

    private static JSONObject start(Context context, JSONObject input) throws Exception {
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
        synchronized (RecorderStore.class) {
            if (startingCapture) throw new IllegalStateException("RECORDING_ALREADY_ACTIVE");
            startingCapture = true;
            releasePlayback();
        }
        try { return RecorderSessions.start(context, title, (int) seconds); }
        finally { synchronized (RecorderStore.class) { startingCapture = false; } }
    }

    static JSONObject publish(Context context, RecorderSessions.Session pending) throws Exception {
        if (pending.file.length() <= 0 || pending.file.length() > RecorderLogic.MAX_BYTES) throw new IOException("RECORDER_SAVE_FAILED");
        ContentResolver resolver = context.getContentResolver();
        if (pending.targetId > 0) {
            if (!targetMissing(context, pending.targetId)) return verify(context, pending, true);
            // A deleted or expired destination cannot be verified. Keep the private file and
            // checkpoint the reset before attempting a replacement for this same session.
            pending.targetId = 0;
            pending.checkpoint();
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Recordings/");
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, pending.info.title() + ".m4a");
        values.put(MediaStore.Audio.Media.TITLE, pending.info.title());
        values.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri;
        try { uri = resolver.insert(COLLECTION, values); }
        catch (RuntimeException failure) { throw new IOException("RECORDER_SAVE_FAILED", failure); }
        if (uri == null) throw new IOException("RECORDER_SAVE_FAILED");
        boolean copied = false;
        try {
            try (FileInputStream source = new FileInputStream(pending.file); OutputStream target = resolver.openOutputStream(uri)) {
                if (target == null) throw new IOException("RECORDER_SAVE_FAILED");
                byte[] buffer = new byte[16384]; int count;
                while ((count = source.read(buffer)) != -1) target.write(buffer, 0, count);
            }
            pending.targetId = ContentUris.parseId(uri);
            pending.checkpoint();
            copied = true;
        } catch (Exception failure) {
            throw new IOException("RECORDER_SAVE_FAILED", failure);
        } finally {
            if (!copied) {
                pending.targetId = 0;
                try { resolver.delete(uri, "is_pending=1", null); }
                catch (Exception failure) { Log.w("TakuRecorder", "Could not remove failed recording publication"); }
            }
        }
        return verify(context, pending, false);
    }

    // The recording list hides pending, moved and reclassified files. Only an affirmative
    // empty lookup in this user's mounted MediaStore can authorize another insert.
    private static boolean targetMissing(Context context, long id) throws IOException {
        Bundle args = new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        Uri file = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL, id);
        try (Cursor cursor = context.getContentResolver().query(file, new String[]{"_id"}, args, null)) {
            if (cursor == null) throw new IOException("RECORDER_SAVE_NOT_VERIFIED");
            if (cursor.getCount() != 0) return false;
            // Inserts through the external audio collection use primary external storage.
            if (context.checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED
                    || !MediaStore.getExternalVolumeNames(context).contains(MediaStore.VOLUME_EXTERNAL_PRIMARY))
                throw new IOException("RECORDER_SAVE_NOT_VERIFIED");
            return true;
        } catch (RuntimeException unavailable) {
            throw new IOException("RECORDER_SAVE_NOT_VERIFIED", unavailable);
        }
    }

    private static JSONObject verify(Context context, RecorderSessions.Session pending, boolean retry) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        Uri uri = ContentUris.withAppendedId(COLLECTION, pending.targetId);
        try {
            // Finish publication if the last attempt stopped after the copy. Only transition
            // our own pending row, never rewrite a visible recording.
            RecorderLogic.Recording saved = null;
            if (retry) {
                try { saved = get(resolver, pending.targetId); }
                catch (IllegalArgumentException notPublished) {
                    if (!"RECORDING_NOT_FOUND".equals(notPublished.getMessage())) throw notPublished;
                }
            }
            if (saved == null) {
                ContentValues done = new ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(uri, done, "is_pending=1", null);
                saved = get(resolver, pending.targetId);
            }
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
            return result;
        } catch (Exception failure) {
            throw new IOException("RECORDER_SAVE_NOT_VERIFIED", failure);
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
