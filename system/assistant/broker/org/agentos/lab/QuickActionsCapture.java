package org.agentos.lab;

import android.system.Os;
import java.io.File;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.agentos.assistant.QuickActionsLogic;
import org.json.JSONObject;

/** Broker-owned, bounded screen capture. Only assistantPeer-gated socket handlers enter this class. */
final class QuickActionsCapture {
    private static final Object LOCK = new Object();
    private static final File STAGING = new File(TaskBroker.ROOT, "quick-actions");
    interface Runtime {
        int currentUser() throws Exception;
        File stage(String name) throws Exception;
        Process capture(File file, int seconds) throws Exception;
        void interrupt(Process process, File stagedFile) throws Exception;
        JSONObject provider(int user, String method, JSONObject args) throws Exception;
    }
    static Runtime runtime = new Runtime() {
        public int currentUser() throws Exception { return PhoneAppCatalog.currentUser(); }
        public File stage(String name) throws Exception { return stageFile(name); }
        public Process capture(File file, int seconds) throws Exception {
            if (seconds == 0) return new ProcessBuilder("/system/bin/screencap", "-p").redirectOutput(file).redirectError(new File("/dev/null")).start();
            File pidFile = stageFile(file.getName() + ".pid");
            // Android's public java.lang.Process has no pid(). The fixed shell exec records its own PID
            // in a private file before replacing itself with screenrecord; all values are argv, never code.
            return new ProcessBuilder("/system/bin/sh", "-c",
                    "echo $$ > \"$1\"; exec /system/bin/screenrecord --time-limit \"$2\" \"$3\"",
                    "taku-screenrecord", pidFile.getPath(), Integer.toString(seconds), file.getPath())
                    .redirectOutput(new File("/dev/null")).redirectError(new File("/dev/null")).start();
        }
        public void interrupt(Process process, File file) throws Exception { terminate(process, file); }
        public JSONObject provider(int user, String method, JSONObject args) throws Exception { return QuickActionsBridge.callProvider(user, method, args); }
    };
    private static Session active;
    private static JSONObject lastCompleted;
    private static int lastUser = -1;
    private static final class Session {
        final String id = UUID.randomUUID().toString(), title;
        // Status exposes the session ID, never the authority to release its indicator.
        final String lease = UUID.randomUUID().toString();
        final int seconds, user;
        final long startedAtMs = System.currentTimeMillis();
        volatile long startedNanos;
        final AtomicBoolean finishing = new AtomicBoolean();
        final CompletableFuture<Void> started = new CompletableFuture<>();
        final CompletableFuture<JSONObject> completed = new CompletableFuture<>();
        volatile Process process;
        File file;
        Session(String title, int seconds, int user) { this.title = title; this.seconds = seconds; this.user = user; }
        JSONObject info() throws Exception {
            return new JSONObject().put("sessionId", id).put("title", title).put("startedAtMs", startedAtMs)
                    .put("elapsedMs", Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos))).put("maxDurationSeconds", seconds);
        }
    }
    private static File stageFile(String name) throws Exception {
        if (!STAGING.isDirectory() && !STAGING.mkdirs()) throw new IOException("INVALID_STAGED_FILE");
        if (!STAGING.getCanonicalFile().equals(STAGING.getAbsoluteFile())) throw new IOException("INVALID_STAGED_FILE");
        Os.chmod(STAGING.getPath(), 0770);
        if (Os.getuid() == 0) Os.chown(STAGING.getPath(), -1, 1000);
        File file = new File(STAGING, name);
        if (!file.createNewFile()) throw new IOException("INVALID_STAGED_FILE");
        try {
            Os.chmod(file.getPath(), 0660);
            if (Os.getuid() == 0) Os.chown(file.getPath(), -1, 1000);
            return file;
        } catch (Exception failure) { remove(file); throw failure; }
    }
    static JSONObject screenshot(String name) throws Exception {
        if (name == null || !name.matches("[a-f0-9-]{36}\\.png")) throw new IOException("INVALID_STAGED_FILE");
        int user = runtime.currentUser(); long now = System.currentTimeMillis();
        File file = runtime.stage(name); Process process = null; boolean handedOff = false;
        try {
            process = runtime.capture(file, 0);
            process.getOutputStream().close();
            if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0
                    || file.length() <= 0 || file.length() > QuickActionsLogic.MAX_IMAGE_BYTES) throw new IOException("SCREENSHOT_FAILED");
            if (runtime.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
            JSONObject result = new JSONObject().put("dateTakenMs", now);
            handedOff = true;
            return result;
        } finally {
            try { if (process != null && process.isAlive()) { process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS); } }
            finally { if (!handedOff) remove(file); }
        }
    }
    static JSONObject control(String action, JSONObject args) throws Exception {
        return switch (action) {
            case "start" -> start(args);
            case "stop" -> stop(args);
            case "status" -> status();
            default -> throw new IOException("QUICK_ACTIONS_ACTION_UNSUPPORTED");
        };
    }
    private static JSONObject status() throws Exception {
        int user = runtime.currentUser();
        synchronized (LOCK) {
            // Reserving the slot and consuming a voucher do not establish a running capture.
            boolean started = active != null && active.user == user && active.started.isDone()
                    && !active.started.isCompletedExceptionally();
            boolean running = started && !active.finishing.get() && active.process.isAlive();
            JSONObject session = running ? active.info() : null;
            return new JSONObject().put("recording", running).put("finalizing", started && !running)
                    .put("activeSession", session == null ? JSONObject.NULL : session)
                    .put("lastCompleted", lastUser == user && lastCompleted != null ? new JSONObject(lastCompleted.toString()) : JSONObject.NULL);
        }
    }
    private static JSONObject start(JSONObject input) throws Exception {
        JSONObject args = new JSONObject(input.toString()); JSONObject confirmation = args.optJSONObject("confirmation"); args.remove("confirmation");
        args = QuickActionsBridge.payload(args.put("action", "screen_record_start"), true); args.remove("action");
        if (confirmation == null || confirmation.optString("voucher").isEmpty() || !args.has("title") || !input.has("maxDurationSeconds"))
            throw new IOException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        String title = args.getString("title"); int seconds = args.getInt("maxDurationSeconds");
        if (!Boolean.FALSE.equals(args.opt("withAudio")) || !SensitiveActionConfirmation.SCREEN_RECORD_FOLDER.equals(args.opt("relativePath"))
                || !title.equals(QuickActionsLogic.title(title, 0))) throw new IOException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        Session pending = new Session(title, seconds, runtime.currentUser());
        synchronized (LOCK) {
            if (active != null) throw new IOException("SCREEN_RECORDING_ALREADY_ACTIVE");
            active = pending;
        }
        try {
            pending.file = runtime.stage(pending.id + ".mp4");
            JSONObject authorized = runtime.provider(pending.user, "consume_screen_record_voucher", args.put("confirmation", confirmation)
                    .put("sessionId", pending.id).put("lease", pending.lease).put("startedAtMs", pending.startedAtMs));
            if (!authorized.optBoolean("authorized") || !pending.id.equals(authorized.optString("sessionId"))
                    || !Boolean.FALSE.equals(authorized.opt("withAudio")) || !SensitiveActionConfirmation.SCREEN_RECORD_FOLDER.equals(authorized.opt("relativePath"))
                    || !pending.title.equals(authorized.optString("title")) || pending.seconds != authorized.optInt("maxDurationSeconds"))
                throw new IOException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
            if (runtime.currentUser() != pending.user) throw new IOException("ANDROID_USER_CHANGED");
            pending.startedNanos = System.nanoTime();
            pending.process = runtime.capture(pending.file, seconds);
            pending.process.getOutputStream().close();
            if (pending.process.waitFor(100, TimeUnit.MILLISECONDS) || !pending.process.isAlive())
                throw new IOException("RECORDING_FAILED");
            if (runtime.currentUser() != pending.user) throw new IOException("ANDROID_USER_CHANGED");
            if (!pending.process.isAlive()) throw new IOException("RECORDING_FAILED");
            pending.started.complete(null);
            Thread watcher = new Thread(() -> watch(pending), "screen-record-completion"); watcher.setDaemon(true); watcher.start();
            return pending.info().put("recording", true);
        } catch (Exception failure) {
            pending.started.completeExceptionally(failure);
            try { if (pending.process != null && pending.process.isAlive()) runtime.interrupt(pending.process, pending.file); }
            finally { cleanup(pending); synchronized (LOCK) { if (active == pending) active = null; } }
            throw failure;
        }
    }
    private static JSONObject stop(JSONObject input) throws Exception {
        JSONObject request = new JSONObject(input.toString());
        Object stopId = request.remove("stopOperationId");
        JSONObject args = QuickActionsBridge.payload(request.put("action", "screen_record_stop"), true);
        int user = runtime.currentUser(); Session pending;
        synchronized (LOCK) {
            pending = active;
            if (pending == null || pending.user != user) throw new IOException("NO_ACTIVE_RECORDING");
            if (args.has("title") && !pending.title.equals(args.opt("title"))
                    || args.has("sessionId") && !pending.id.equals(args.getString("sessionId"))) throw new IOException("RECORDING_SESSION_MISMATCH");
        }
        pending.started.get(15, TimeUnit.SECONDS);
        finish(pending, true, stopId);
        try { return new JSONObject(pending.completed.get(35, TimeUnit.SECONDS).toString()); }
        catch (java.util.concurrent.ExecutionException failed) {
            if (failed.getCause() instanceof Exception failure) throw failure;
            throw new IOException("RECORDING_FINALIZE_FAILED", failed);
        }
    }
    private static void watch(Session pending) {
        try {
            long limit = TimeUnit.SECONDS.toNanos(pending.seconds);
            while (true) {
                long remaining = limit - (System.nanoTime() - pending.startedNanos);
                if (remaining <= 0 || pending.file.length() > QuickActionsLogic.MAX_VIDEO_BYTES || runtime.currentUser() != pending.user) {
                    finish(pending, true, null); return;
                }
                if (pending.process.waitFor(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS)) break;
            }
            finish(pending, false, null);
        } catch (Exception failure) { finish(pending, true, null); }
    }
    private static void finish(Session pending, boolean interrupt, Object stopId) {
        if (!pending.finishing.compareAndSet(false, true)) return;
        JSONObject result = null; Exception failure = null;
        try {
            if (interrupt && pending.process.isAlive()) runtime.interrupt(pending.process, pending.file);
            if (pending.process.isAlive() || pending.process.exitValue() != 0) throw new IOException("RECORDING_FAILED");
            if (runtime.currentUser() != pending.user) throw new IOException("ANDROID_USER_CHANGED");
            result = runtime.provider(pending.user, "finish_screen_record",
                    new JSONObject().put("sessionId", pending.id).put("lease", pending.lease)
                            .put("stopOperationId", stopId).put("stagedName", pending.file.getName()));
            if (!result.optBoolean("stopped") || !pending.id.equals(result.optString("sessionId"))
                    || !Boolean.FALSE.equals(result.opt("withAudio")) || result.optLong("mediaId") <= 0) throw new IOException("MEDIA_SAVE_NOT_VERIFIED");
        } catch (Exception error) { result = null; failure = error; }
        finally {
            cleanup(pending);
            synchronized (LOCK) {
                if (active == pending) active = null;
                lastUser = pending.user;
                try { lastCompleted = result != null ? new JSONObject(result.toString())
                        : new JSONObject().put("sessionId", pending.id).put("stopped", true).put("saved", false)
                            .put("code", failure != null && failure.getMessage() != null && QuickActionsLogic.ERRORS.contains(failure.getMessage()) ? failure.getMessage() : "RECORDING_FINALIZE_FAILED"); }
                catch (Exception ignored) { lastCompleted = null; }
            }
            if (failure == null) pending.completed.complete(result); else pending.completed.completeExceptionally(failure);
        }
    }
    /** SIGINT lets screenrecord write the MP4 moov atom; SIGKILL is a failed finalization. */
    private static void terminate(Process process, File stagedFile) throws Exception {
        if (!process.isAlive()) return;
        try {
            File pidFile = new File(stagedFile.getPath() + ".pid");
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (pidFile.length() == 0 && process.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
            if (!process.isAlive()) return;
            if (pidFile.length() <= 0 || pidFile.length() > 24) throw new IOException("RECORDING_FINALIZE_FAILED");
            String pid = new String(java.nio.file.Files.readAllBytes(pidFile.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
            if (!pid.matches("[1-9][0-9]{0,9}")) throw new IOException("RECORDING_FINALIZE_FAILED");
            Process signal = new ProcessBuilder("/system/bin/kill", "-2", pid)
                    .redirectOutput(new File("/dev/null")).redirectError(new File("/dev/null")).start();
            signal.getOutputStream().close();
            if (!signal.waitFor(1, TimeUnit.SECONDS)) { signal.destroyForcibly(); throw new IOException("RECORDING_FINALIZE_FAILED"); }
            if (!process.waitFor(4, TimeUnit.SECONDS)) throw new IOException("RECORDING_FINALIZE_TIMEOUT");
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(1, TimeUnit.SECONDS); }
        }
    }
    private static void cleanup(Session pending) {
        if (pending.process != null && pending.process.isAlive()) pending.process.destroyForcibly();
        try { runtime.provider(pending.user, "release_screen_record", new JSONObject().put("sessionId", pending.id).put("lease", pending.lease)); }
        catch (Exception ignored) { /* finish_screen_record already releases the same host. */ }
        remove(pending.file);
        if (pending.file != null) remove(new File(pending.file.getPath() + ".pid"));
    }
    private static void remove(File file) { if (file != null && file.exists()) file.delete(); }
    private QuickActionsCapture() {}
}
