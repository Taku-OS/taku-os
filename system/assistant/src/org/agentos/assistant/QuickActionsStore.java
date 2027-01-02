package org.agentos.assistant;

import android.app.KeyguardManager;
import android.app.WallpaperColors;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.PersistableBundle;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** All public operations use Android's clipboard, wallpaper and shared media library. */
final class QuickActionsStore {
    private static JSONObject indicatorSession;
    private static Thread indicatorStop;
    private static final int STATUS_TIMEOUT_MS = 3_000;
    private static final Object INDICATOR_LOCK = new Object();
    // One slot per slow method, including the broker's callbacks. A waiting start/stop
    // must never occupy the worker needed to consume its voucher or save its output.
    private static final Set<String> SLOW = Set.of("screenshot", "resolve_action", "wallpaper_set",
            "screen_record_start", "screen_record_stop", "screen_record_status", "consume_screen_record_voucher", "finish_screen_record");
    private static final NativeProviderJobs JOBS = new NativeProviderJobs("quick-actions", SLOW.size(), SLOW.size());
    private static final ThreadLocal<String> STOP_OWNER = new ThreadLocal<>();
    private static final ThreadLocal<Long> DEADLINE = new ThreadLocal<>();

    static JSONObject dispatch(Context context, int uid, String method, JSONObject input) throws Exception {
        if (NativeProviderJobs.handles(method)) {
            fields(input, Set.of("operationId"));
            return JOBS.call(uid, method, input, null, false, null);
        }
        if (method == null || !SLOW.contains(method)) return call(context, method, input);
        if (QuickActionsLogic.SENSITIVE.contains(method) || method.equals("consume_screen_record_voucher")) requireConfirmation(input);
        // Stopping the process cannot be undone, but its pending publication can
        // still be cancelled via the original stop ticket.
        boolean cancellable = !method.equals("screen_record_start");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(method.equals("finish_screen_record") ? 22 : 30);
        return JOBS.call(uid, method, input, method, cancellable, () -> {
            DEADLINE.set(deadline);
            if (method.equals("finish_screen_record") && input.has("stopOperationId"))
                STOP_OWNER.set(input.optString("stopOperationId"));
            try { checkActive(); return call(context, method, input); }
            finally { DEADLINE.remove(); STOP_OWNER.remove(); }
        });
    }

    static void requireForeground(Context context) throws IOException {
        android.os.UserManager users = context.getSystemService(android.os.UserManager.class);
        if (users == null || !users.isUserForeground()) throw new IOException("ANDROID_USER_CHANGED");
    }

    static void checkActive() throws IOException {
        NativeProviderJobs.checkCancelled();
        String owner = STOP_OWNER.get();
        if (owner != null) JOBS.checkParent(owner, "screen_record_stop");
        Long deadline = DEADLINE.get();
        if (deadline != null && System.nanoTime() - deadline >= 0) throw new IOException("OPERATION_TIMEOUT");
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        if (method == null) throw new IllegalArgumentException("QUICK_ACTIONS_ACTION_UNSUPPORTED");
        if (Set.of("screen_record_start", "wallpaper_set", "consume_screen_record_voucher").contains(method)) requireConfirmation(input);
        if (!method.equals("release_screen_record")) requireForeground(context);
        if (method.equals("resolve_action")) {
            JSONObject args = new JSONObject(input.toString()); args.remove("action");
            if (!"wallpaper_set".equals(input.optString("action"))) throw new IllegalArgumentException("QUICK_ACTIONS_ACTION_UNSUPPORTED");
            args = validate("wallpaper_set", args, false);
            return QuickActionsMedia.image(context.getContentResolver(), args.getLong("mediaId"), args.getString("target")).metadata();
        }
        if (method.equals("consume_screen_record_voucher")) return consumeScreenRecord(context, input);
        if (method.equals("finish_screen_record") || method.equals("release_screen_record")) return finishScreenRecord(context, method, input);
        JSONObject args = validate(method, input, true);
        return switch (method) {
            case "screenshot" -> {
                // The same cancellable worker owns capture and publication, even if
                // the socket read ignores an interrupt during screencap.
                String name = UUID.randomUUID() + ".png";
                File file = new File(QuickActionsMedia.STAGING, name);
                try {
                    JSONObject capture = NativeClient.exchange(new JSONObject().put("op", "quickActionsScreencap").put("stagedName", name));
                    file = QuickActionsMedia.staged(name, "png");
                    checkActive();
                    yield QuickActionsMedia.screenshot(context, file, capture.getLong("dateTakenMs"));
                } finally { remove(file); }
            }
            case "screen_record_status" -> {
                // Bound even a trickling reply. A socket read can consume the interrupt,
                // so check the ticket again before returning any late observation.
                JSONObject status;
                try {
                    status = NativeClient.exchangeWhole(new JSONObject().put("op", "quickActionsScreenRecord")
                            .put("action", "status").put("arguments", args), STATUS_TIMEOUT_MS);
                } catch (java.net.SocketTimeoutException timeout) {
                    throw new IOException("OPERATION_TIMEOUT", timeout);
                }
                requireForeground(context);
                checkActive();
                yield status;
            }
            case "screen_record_start", "screen_record_stop" -> {
                if (method.equals("screen_record_start") && (!input.has("title") || !input.has("maxDurationSeconds")))
                    throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
                if (method.equals("screen_record_stop")) args.put("stopOperationId", NativeProviderJobs.currentOperationId());
                checkActive();
                yield NativeClient.exchange(new JSONObject().put("op", "quickActionsScreenRecord")
                        .put("action", method.substring("screen_record_".length())).put("arguments", args));
            }
            case "clipboard_get" -> clipboard(context);
            case "clipboard_set" -> setClipboard(context, args);
            case "clipboard_clear" -> {
                ClipboardManager manager = clipboardManager(context); manager.clearPrimaryClip();
                if (manager.hasPrimaryClip()) throw new IOException("CLIPBOARD_UPDATE_NOT_VERIFIED");
                clipboardManager(context);
                yield new JSONObject().put("cleared", true);
            }
            case "wallpaper_get" -> wallpaper(context);
            case "wallpaper_set" -> setWallpaper(context, args);
            default -> throw new IllegalArgumentException("QUICK_ACTIONS_ACTION_UNSUPPORTED");
        };
    }
    static JSONObject validate(String action, JSONObject input, boolean frozen) throws Exception {
        Map<String, Object> values = new LinkedHashMap<>(); JSONObject confirmation = input.optJSONObject("confirmation");
        for (var keys = input.keys(); keys.hasNext();) { String key = keys.next();
            if (key.equals("confirmation") && QuickActionsLogic.SENSITIVE.contains(action)) continue;
            values.put(key, input.get(key));
        }
        JSONObject result = new JSONObject(QuickActionsLogic.arguments(action, values, frozen));
        if (confirmation != null) result.put("confirmation", confirmation);
        return result;
    }
    private static void fields(JSONObject input, Set<String> allowed) {
        for (var keys = input.keys(); keys.hasNext();) if (!allowed.contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }
    static void requireConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null) throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        for (String key : new String[]{"key", "threadId", "turnId", "voucher"})
            if (!(confirmation.opt(key) instanceof String value) || value.isEmpty()) throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
    }
    static void consumeConfirmation(JSONObject input, String decision) {
        requireConfirmation(input); JSONObject confirmation = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"), decision, confirmation.optString("voucher")))
            throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
    }
    private static JSONObject consumeScreenRecord(Context context, JSONObject input) throws Exception {
        fields(input, Set.of("title", "maxDurationSeconds", "withAudio", "relativePath", "confirmation", "sessionId", "lease", "startedAtMs"));
        String id = input.getString("sessionId");
        if (!id.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("INVALID_SESSION_ID");
        if (!(input.opt("lease") instanceof String lease) || !lease.matches("[a-f0-9-]{36}") || lease.equals(id))
            throw new IllegalArgumentException("RECORDING_SESSION_MISMATCH");
        JSONObject args = new JSONObject(input.toString()); args.remove("sessionId"); args.remove("startedAtMs"); args.remove("lease");
        if (!args.has("maxDurationSeconds")) throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        args = validate("screen_record_start", args, true);
        String title = args.getString("title"); int seconds = args.getInt("maxDurationSeconds");
        JSONObject session = new JSONObject().put("sessionId", id).put("title", title).put("maxDurationSeconds", seconds)
                .put("startedAtMs", QuickActionsLogic.integer(input.opt("startedAtMs"), 1, Long.MAX_VALUE, "INVALID_ARGUMENT"));
        synchronized (INDICATOR_LOCK) {
            if (indicatorSession != null) throw new IOException("SCREEN_RECORDING_ALREADY_ACTIVE");
            consumeConfirmation(args, UiConfirmationVouchers.quickActionDecision("screen_record_start", args));
            indicatorSession = new JSONObject(session.toString()).put("lease", lease);
        }
        try {
            ScreenRecordIndicatorService.acquire(context, id);
            checkActive();
            // If the broker dies, screenrecord still has --time-limit. Do not
            // leave its service and reservation alive forever after that limit.
            ScreenRecordIndicatorService.expire(() -> releaseIndicator(context, id), seconds);
        }
        catch (Exception failure) { releaseIndicator(context, id); throw new IOException("SCREEN_RECORD_SERVICE_UNAVAILABLE", failure); }
        return new JSONObject(session.toString()).put("withAudio", false).put("relativePath", args.getString("relativePath")).put("authorized", true);
    }
    private static JSONObject finishScreenRecord(Context context, String method, JSONObject input) throws Exception {
        fields(input, method.equals("release_screen_record") ? Set.of("sessionId", "lease") : Set.of("sessionId", "lease", "stagedName", "stopOperationId"));
        String id = input.getString("sessionId"); JSONObject session;
        synchronized (INDICATOR_LOCK) {
            if (indicatorSession == null || !id.equals(indicatorSession.optString("sessionId"))
                    || !indicatorSession.getString("lease").equals(input.opt("lease"))) throw new IOException("RECORDING_SESSION_MISMATCH");
            session = new JSONObject(indicatorSession.toString());
        }
        if (method.equals("release_screen_record")) { releaseIndicator(context, id); return new JSONObject().put("released", true); }
        File file = null;
        try {
            if (!(id + ".mp4").equals(input.getString("stagedName"))) throw new IOException("INVALID_STAGED_FILE");
            file = QuickActionsMedia.staged(input.getString("stagedName"), "mp4");
            return QuickActionsMedia.video(context, file, session.getString("title"), session.getLong("startedAtMs"), session.getInt("maxDurationSeconds"))
                    .put("stopped", true).put("sessionId", id);
        } finally { try { if (file != null) remove(file); } finally { releaseIndicator(context, id); } }
    }
    private static void releaseIndicator(Context context, String id) {
        synchronized (INDICATOR_LOCK) {
            if (indicatorSession == null || !id.equals(indicatorSession.optString("sessionId"))) return;
            // Keep reservation until the stop request is issued; a new session cannot lose its notification.
            try { ScreenRecordIndicatorService.release(context, id); }
            finally { indicatorSession = null; indicatorStop = null; }
        }
    }
    static void stopFromIndicator(String id) {
        synchronized (INDICATOR_LOCK) {
            if (id == null || indicatorSession == null || !id.equals(indicatorSession.optString("sessionId"))
                    || indicatorStop != null) return;
            Thread worker = new Thread(() -> {
                try {
                    NativeClient.exchangeWhole(new JSONObject().put("op", "quickActionsScreenRecord").put("action", "stop")
                            .put("arguments", new JSONObject().put("sessionId", id)), 45_000);
                } catch (Exception failure) {
                    // Only the broker releases the lease. A failed stop must remain retryable.
                    android.util.Log.w("TakuQuickActions", "Screen recording stop failed");
                } finally {
                    synchronized (INDICATOR_LOCK) {
                        // Release may already have admitted a new recording and its own stop.
                        if (indicatorStop == Thread.currentThread()) indicatorStop = null;
                    }
                }
            }, "screen-record-notification");
            worker.setDaemon(true);
            worker.start();
            indicatorStop = worker;
        }
    }
    private static ClipboardManager clipboardManager(Context context) throws IOException {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        if (keyguard == null || keyguard.isDeviceLocked() || keyguard.isKeyguardLocked()) throw new IOException("CLIPBOARD_LOCKED");
        if (context.checkSelfPermission("android.permission.READ_CLIPBOARD_IN_BACKGROUND") != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("QUICK_ACTIONS_PERMISSION_DENIED");
        ClipboardManager manager = context.getSystemService(ClipboardManager.class);
        if (manager == null) throw new IOException("QUICK_ACTIONS_SOURCE_UNAVAILABLE");
        return manager;
    }
    private static JSONObject clipboard(Context context) throws Exception {
        ClipboardManager manager = clipboardManager(context);
        if (!manager.hasPrimaryClip()) { clipboardManager(context); return emptyClipboard(); }
        ClipData clip = manager.getPrimaryClip();
        clipboardManager(context);
        if (clip == null || clip.getItemCount() == 0) return emptyClipboard();
        // Bind metadata to the same ClipData snapshot if another application replaced the clipboard between reads.
        ClipDescription description = clip.getDescription();
        boolean flagged = description.getExtras() != null && description.getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false);
        boolean secret = false; long length = 0; StringBuilder text = new StringBuilder();
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i); CharSequence raw = item.getText();
            secret |= QuickActionsLogic.secret(item.getHtmlText());
            if (raw == null) continue;
            String value = raw.toString();
            secret |= QuickActionsLogic.secret(value);
            if (length > 0) { length++; if (text.length() < QuickActionsLogic.MAX_TEXT + 1) text.append('\n'); }
            length += value.length();
            int remaining = QuickActionsLogic.MAX_TEXT + 1 - text.length();
            if (remaining > 0) text.append(QuickActionsLogic.truncate(value, remaining));
        }
        String label = description.getLabel() == null ? null : description.getLabel().toString();
        secret |= QuickActionsLogic.secret(label) || QuickActionsLogic.secret(text.toString());
        boolean redacted = flagged || secret;
        JSONArray types = new JSONArray();
        for (int i = 0; !redacted && i < description.getMimeTypeCount(); i++) {
            String type = description.getMimeType(i); types.put(QuickActionsLogic.secret(type) ? "[redacted]" : QuickActionsLogic.truncate(type, 256));
        }
        JSONObject result = new JSONObject().put("hasClip", true).put("redacted", redacted)
                .put("text", redacted || length == 0 ? JSONObject.NULL : QuickActionsLogic.truncate(text.toString(), QuickActionsLogic.MAX_TEXT))
                .put("charLength", length).put("truncated", !redacted && length > QuickActionsLogic.MAX_TEXT).put("mimeTypes", types)
                .put("label", redacted || label == null ? JSONObject.NULL : QuickActionsLogic.truncate(label, 100))
                .put("timestampMs", description.getTimestamp());
        if (redacted) result.put("redactionReason", flagged ? "SENSITIVE_CLIPBOARD_FLAG" : "OTP_OR_SECRET_DETECTED");
        clipboardManager(context);
        return result;
    }
    private static JSONObject emptyClipboard() throws Exception {
        return new JSONObject().put("hasClip", false).put("redacted", false).put("text", JSONObject.NULL).put("mimeTypes", new JSONArray());
    }
    private static JSONObject setClipboard(Context context, JSONObject args) throws Exception {
        String text = args.getString("text"), label = args.getString("label"); boolean sensitive = args.getBoolean("sensitive");
        ClipData clip = ClipData.newPlainText(label, text);
        PersistableBundle extras = new PersistableBundle(); extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, sensitive); clip.getDescription().setExtras(extras);
        ClipboardManager manager = clipboardManager(context); manager.setPrimaryClip(clip);
        ClipData actual = manager.getPrimaryClip();
        if (actual == null || actual.getItemCount() != 1 || actual.getItemAt(0).getText() == null || !text.contentEquals(actual.getItemAt(0).getText())
                || actual.getDescription().getLabel() == null || !label.contentEquals(actual.getDescription().getLabel())
                || actual.getDescription().getExtras() == null || actual.getDescription().getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) != sensitive)
            throw new IOException("CLIPBOARD_UPDATE_NOT_VERIFIED");
        return new JSONObject().put("set", true).put("charLength", text.length())
                .put("label", sensitive || QuickActionsLogic.secret(label) ? JSONObject.NULL : label).put("sensitive", sensitive);
    }
    private static WallpaperManager wallpaperManager(Context context) throws IOException {
        WallpaperManager manager = context.getSystemService(WallpaperManager.class);
        if (manager == null) throw new IOException("WALLPAPER_UNAVAILABLE");
        return manager;
    }
    private static JSONObject wallpaper(Context context) throws Exception {
        WallpaperManager manager = wallpaperManager(context); WallpaperInfo info = manager.getWallpaperInfo();
        int home = manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM), lock = manager.getWallpaperId(WallpaperManager.FLAG_LOCK);
        return new JSONObject().put("wallpaperSupported", manager.isWallpaperSupported()).put("setWallpaperAllowed", manager.isSetWallpaperAllowed())
                .put("desiredMinimumWidth", manager.getDesiredMinimumWidth()).put("desiredMinimumHeight", manager.getDesiredMinimumHeight())
                .put("systemWallpaperId", home).put("lockWallpaperId", lock).put("hasSeparateLockWallpaper", lock > 0 && lock != home)
                .put("isLiveWallpaper", info != null).put("liveWallpaperPackage", info == null ? JSONObject.NULL : info.getPackageName())
                .put("liveWallpaperService", info == null ? JSONObject.NULL : info.getServiceName())
                .put("systemColors", colors(manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)))
                .put("lockColors", colors(manager.getWallpaperColors(WallpaperManager.FLAG_LOCK)));
    }
    private static Object colors(WallpaperColors colors) throws Exception {
        return colors == null ? JSONObject.NULL : new JSONObject().put("primary", color(colors.getPrimaryColor()))
                .put("secondary", color(colors.getSecondaryColor())).put("tertiary", color(colors.getTertiaryColor()));
    }
    private static Object color(Color color) { return color == null ? JSONObject.NULL : String.format(java.util.Locale.ROOT, "#%06X", color.toArgb() & 0xffffff); }
    private static JSONObject setWallpaper(Context context, JSONObject input) throws Exception {
        String decision = UiConfirmationVouchers.quickActionDecision("wallpaper_set", input);
        consumeConfirmation(input, decision);
        String target = input.getString("target");
        WallpaperManager manager = wallpaperManager(context);
        if (!manager.isWallpaperSupported() || !manager.isSetWallpaperAllowed()) throw new IOException("WALLPAPER_UNAVAILABLE");
        QuickActionsMedia.Image image = QuickActionsMedia.image(context.getContentResolver(), input.getLong("mediaId"), target);
        if (!decision.equals(UiConfirmationVouchers.quickActionDecision("wallpaper_set", image.metadata())))
            throw new IOException("MEDIA_CHANGED");
        int flags = target.equals("home") ? WallpaperManager.FLAG_SYSTEM : target.equals("lock") ? WallpaperManager.FLAG_LOCK
                : WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK;
        requireForeground(context);
        checkActive();
        int applied = manager.setStream(new ByteArrayInputStream(image.bytes()), null, true, flags);
        int home = manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM), lock = manager.getWallpaperId(WallpaperManager.FLAG_LOCK);
        if (applied <= 0 || (flags & WallpaperManager.FLAG_SYSTEM) != 0 && home != applied
                || target.equals("lock") && lock != applied || target.equals("both") && lock > 0 && lock != applied)
            throw new IOException("WALLPAPER_UPDATE_NOT_VERIFIED");
        return image.metadata().put("applied", true).put("systemWallpaperId", home).put("lockWallpaperId", lock);
    }
    private static void remove(File file) {
        if (file.exists() && !file.delete()) android.util.Log.w("TakuQuickActions", "Could not remove staged capture");
    }
    private QuickActionsStore() {}
}
