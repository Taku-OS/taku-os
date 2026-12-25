package org.agentos.assistant;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** A single slot covers startup, capture, finalization and retry. Only the worker touches audio or publishes. */
final class RecorderSessions {
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), work -> daemon(work, "voice-recorder"));
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1,
            work -> daemon(work, "voice-recorder-deadline"));
    static { TIMER.setRemoveOnCancelPolicy(true); }

    private static Thread daemon(Runnable work, String name) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    private enum Phase { STARTING, RECORDING, STOPPING, SAVING, PENDING_SAVE }
    private static final Object LOCK = new Object();
    private static Session current;
    private static JSONObject lastResult;
    private static volatile boolean loaded;

    static final class Session {
        final RecorderLogic.ActiveSession info;
        final File file;
        private final File marker;
        private final CompletableFuture<JSONObject> started = new CompletableFuture<>();
        private CompletableFuture<JSONObject> stopped;
        private Phase phase = Phase.STARTING;
        private long startedElapsedMs = SystemClock.elapsedRealtime();
        private RecorderCapture capture;
        private ScheduledFuture<?> deadline;
        private volatile String warning;
        long targetId;

        Session(Context context, RecorderLogic.ActiveSession info) {
            this.info = info;
            file = new File(context.getNoBackupFilesDir(), "voice-memo.m4a");
            marker = new File(context.getNoBackupFilesDir(), "voice-memo.json");
        }
        String id() { return info.sessionId(); }
        private JSONObject metadata() throws Exception {
            return new JSONObject().put("sessionId", id()).put("title", info.title())
                    .put("startedAtMs", info.startedAtMs()).put("maxDurationSeconds", info.maxDurationSeconds())
                    .put("warning", warning);
        }
        // Commit the target ID before making the MediaStore row visible. On a retry, verify that
        // same row rather than inserting a second one when just its metadata read failed.
        void checkpoint() throws Exception {
            File temporary = new File(marker.getParentFile(), "voice-memo.json.new");
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                out.write(metadata().put("targetId", targetId).toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(temporary.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        private void clearFiles() {
            if (file.exists() && !file.delete()) Log.w("TakuRecorder", "Could not remove recording staging file");
            if (marker.exists() && !marker.delete()) Log.w("TakuRecorder", "Could not remove recording marker");
        }
    }

    private static void load(Context context) throws Exception {
        if (loaded) return;
        // Independent of the state lock. This happens only on the first call after process start.
        synchronized (RecorderSessions.class) {
            if (loaded) return;
            File marker = new File(context.getNoBackupFilesDir(), "voice-memo.json");
            if (marker.isFile()) {
                JSONObject data = new JSONObject(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8));
                Session session = new Session(context, new RecorderLogic.ActiveSession(data.getString("sessionId"),
                        data.getString("title"), data.getLong("startedAtMs"), data.getInt("maxDurationSeconds")));
                if (session.file.isFile() && session.file.length() > 0) {
                    session.targetId = data.optLong("targetId");
                    session.warning = data.optString("warning", null);
                    session.phase = Phase.PENDING_SAVE;
                    current = session;
                }
            }
            loaded = true;
        }
    }

    static JSONObject status(Context context) throws Exception {
        load(context);
        synchronized (LOCK) {
            Session s = current;
            boolean pending = s != null && (s.phase == Phase.SAVING || s.phase == Phase.PENDING_SAVE);
            JSONObject state = s == null ? null : s.metadata().put("phase", s.phase.name())
                    .put("elapsedMs", Math.max(0, SystemClock.elapsedRealtime() - s.startedElapsedMs));
            return new JSONObject().put("recording", s != null && s.phase == Phase.RECORDING)
                    .put("activeSession", s == null || pending ? JSONObject.NULL : state)
                    .put("pendingSave", pending ? state : JSONObject.NULL)
                    .put("lastResult", lastResult == null ? JSONObject.NULL : new JSONObject(lastResult.toString()));
        }
    }

    static JSONObject start(Context context, String title, int seconds) throws Exception {
        load(context);
        Session session = new Session(context, new RecorderLogic.ActiveSession(UUID.randomUUID().toString(),
                title, System.currentTimeMillis(), seconds));
        synchronized (LOCK) {
            if (current != null) throw new IllegalStateException(current.phase == Phase.PENDING_SAVE
                    ? "RECORDER_SAVE_PENDING" : "RECORDING_ALREADY_ACTIVE");
            current = session;
            WORKER.execute(() -> open(context, session));
        }
        return await(session, session.started);
    }

    private static void open(Context context, Session s) {
        boolean claimed = false;
        try {
            RecorderCapture.claim(context);
            claimed = true;
            try { VoiceRecorderService.acquire(context, s.id()); }
            catch (Exception failure) { throw new IOException("RECORDER_SERVICE_UNAVAILABLE", failure); }
            synchronized (LOCK) {
                if (s.phase == Phase.STOPPING) throw new IOException("RECORDING_CANCELLED");
            }
            s.capture = new RecorderCapture(s.file, RecorderLogic.MAX_BYTES, code -> finish(context, s.id(), code));
            s.capture.start();
            synchronized (LOCK) {
                s.startedElapsedMs = SystemClock.elapsedRealtime();
                if (s.phase == Phase.STARTING) {
                    s.phase = Phase.RECORDING;
                    s.deadline = TIMER.schedule(() -> finish(context, s.id(), null), s.info.maxDurationSeconds(), TimeUnit.SECONDS);
                }
                s.started.complete(s.metadata().put("recording", s.phase == Phase.RECORDING).put("phase", s.phase.name()));
            }
        } catch (Exception failure) {
            if (claimed) release(context, s);
            s.clearFiles();
            synchronized (LOCK) {
                if (current == s) current = null;
                lastResult = error(s, failure);
                s.started.completeExceptionally(failure);
                if (s.stopped != null) s.stopped.completeExceptionally(failure);
            }
        }
    }

    static JSONObject stop(Context context, String id) throws Exception {
        load(context);
        Session s;
        CompletableFuture<JSONObject> result;
        synchronized (LOCK) {
            s = current;
            if (s == null) {
                if (id != null && lastResult != null && id.equals(lastResult.optString("sessionId"))
                        && lastResult.has("recording")) return new JSONObject(lastResult.toString());
                throw new IllegalStateException("NO_ACTIVE_RECORDING");
            }
            if (id != null && !s.id().equals(id)) throw new IllegalArgumentException("RECORDING_SESSION_MISMATCH");
            if (s.phase == Phase.PENDING_SAVE && id == null) throw new IllegalStateException("RECORDER_SAVE_PENDING");
            result = scheduleStop(context, s);
        }
        return await(s, result);
    }

    // All callbacks carry the originating session ID. A delayed notification from a previous
    // recording cannot stop a newer recording or retry an unrequested publication.
    static void finish(Context context, String id, String reason) {
        boolean silenced = "CAPTURE_SILENCED".equals(reason);
        synchronized (LOCK) {
            Session s = current;
            if (s == null || !s.id().equals(id) || s.phase == Phase.SAVING || s.phase == Phase.PENDING_SAVE) return;
            if (reason != null && s.warning == null) s.warning = reason;
            scheduleStop(context, s);
        }
        if (silenced) {
            try { VoiceRecorderService.warnSilenced(context); }
            catch (RuntimeException unavailable) { Log.w("TakuRecorder", "Could not post interrupted recording notification"); }
        }
    }

    private static CompletableFuture<JSONObject> scheduleStop(Context context, Session s) {
        if (s.phase == Phase.STOPPING || s.phase == Phase.SAVING) return s.stopped;
        if (s.deadline != null) s.deadline.cancel(false);
        boolean retry = s.phase == Phase.PENDING_SAVE;
        s.phase = retry ? Phase.SAVING : Phase.STOPPING;
        s.stopped = new CompletableFuture<>();
        WORKER.execute(() -> close(context, s, retry));
        return s.stopped;
    }

    private static void release(Context context, Session s) {
        try { if (s.capture != null) s.capture.release(); }
        catch (RuntimeException ignored) { Log.w("TakuRecorder", "Could not release microphone"); }
        RecorderCapture.releaseClaim(context);
        try { VoiceRecorderService.release(context, s.id()); }
        catch (RuntimeException ignored) { Log.w("TakuRecorder", "Could not release foreground service"); }
    }

    private static void close(Context context, Session s, boolean finalized) {
        synchronized (LOCK) { if (current != s) return; } // Startup failed before the queued stop.
        try {
            if (!finalized) {
                try { s.capture.stop(); finalized = true; }
                finally { release(context, s); }
                synchronized (LOCK) { s.phase = Phase.SAVING; }
            }
            s.checkpoint();
            JSONObject item = RecorderStore.publish(context, s);
            JSONObject result = new JSONObject().put("stopped", true).put("sessionId", s.id())
                    .put("recording", item).put("warning", s.warning).put("interrupted", s.warning != null);
            s.clearFiles();
            synchronized (LOCK) {
                lastResult = result;
                current = null;
                s.stopped.complete(result);
            }
        } catch (Exception failure) {
            if (!finalized) s.clearFiles();
            synchronized (LOCK) {
                if (finalized) s.phase = Phase.PENDING_SAVE;
                else current = null;
                lastResult = error(s, failure);
                s.stopped.completeExceptionally(failure);
            }
        }
    }

    private static JSONObject error(Session s, Exception failure) {
        String message = failure.getMessage();
        String code = message != null && RecorderLogic.ERRORS.contains(message) ? message : "RECORDING_FAILED";
        try { return new JSONObject().put("sessionId", s.id()).put("error", code).put("warning", s.warning); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static JSONObject await(Session session, CompletableFuture<JSONObject> result) throws Exception {
        try { return result.get(100, TimeUnit.MILLISECONDS); }
        catch (TimeoutException inProgress) {
            // Do not tie up Binder for service startup, codec drain or MediaStore I/O.
            synchronized (LOCK) {
                return session.metadata().put("pending", true).put("phase", session.phase.name());
            }
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception error) throw error;
            throw failed;
        }
    }

    private RecorderSessions() {}
}
