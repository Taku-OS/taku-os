package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.agentos.lab.SensitiveActionConfirmation;
import org.agentos.lab.SmsConfirmation;
import org.json.JSONObject;

/**
 * In-memory, one-time confirmation vouchers minted exclusively inside {@code org.agentos.assistant}
 * ({@code taku_system_app}) when the user interacts with a trusted UI confirmation surface
 * ({@link AgentGatewayProvider}, {@link BackgroundScreenTasks}, or {@link ConversationQuestionCardsService}).
 *
 * <p>{@code taku_broker} verifies and atomically consumes a voucher over the SELinux-protected
 * {@code taku-account-token} socket ({@code neverallow}-blocked for both {@code taku_agent_worker}
 * and {@code shell}) before executing a confirmed {@code taku_service} call.
 */
public final class UiConfirmationVouchers {
    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_LIVE = 64;
    private static final SecureRandom RNG = new SecureRandom();
    private static final LinkedHashMap<String, Entry> LIVE_UI = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Entry> LIVE_OPEN_ACCESS = new LinkedHashMap<>();

    private static LinkedHashMap<String, Entry> bucketFor(String threadId) {
        return "open-access".equals(threadId) ? LIVE_OPEN_ACCESS : LIVE_UI;
    }

    private static final class Entry {
        final String threadId;
        final String turnId;
        final String decision;
        final byte[] tokenUtf8;
        final long expiresAtNanos;

        Entry(String threadId, String turnId, String decision, byte[] tokenUtf8, long expiresAtNanos) {
            this.threadId = threadId;
            this.turnId = turnId;
            this.decision = decision;
            this.tokenUtf8 = tokenUtf8;
            this.expiresAtNanos = expiresAtNanos;
        }
    }

    private UiConfirmationVouchers() {}

    private static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.endsWith("." + name) || tool.endsWith("/" + name) || tool.endsWith("__" + name);
    }

    /** Called only by trusted UI action handlers using the broker's frozen pending-card arguments. */
    public static String smsDecision(JSONObject params) {
        if (params == null) return null;
        String tool = params.optString("tool");
        if (!matchesTool(tool, "sms")) return null;
        JSONObject args = params.optJSONObject("arguments");
        if (args == null || !"send".equals(args.optString("action"))) return null;
        if (!(args.opt("address") instanceof String address) || !(args.opt("body") instanceof String body)
                || args.has("contactId") || args.has("threadId")) throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        return SmsConfirmation.decision(address, body);
    }

    static String quickActionDecision(String action, JSONObject args) {
        if (action.equals("screen_record_start") && args.opt("title") instanceof String title
                && args.opt("withAudio") instanceof Boolean audio && args.opt("relativePath") instanceof String folder)
            return SensitiveActionConfirmation.screenRecordStartDecision(title, (int) positive(args, "maxDurationSeconds", 180), audio, folder);
        if (action.equals("wallpaper_set") && args.opt("target") instanceof String target && args.opt("imageSha256") instanceof String digest
                && args.opt("volumeName") instanceof String volume && args.opt("displayName") instanceof String name
                && args.opt("mimeType") instanceof String mime && args.opt("relativePath") instanceof String path)
            return SensitiveActionConfirmation.wallpaperSetDecision(positive(args, "mediaId", Long.MAX_VALUE), target, digest, volume,
                    positive(args, "generationModified", Long.MAX_VALUE), path, name, mime,
                    (int) positive(args, "width", 16384), (int) positive(args, "height", 16384));
        throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
    }

    private static long positive(JSONObject args, String key, long max) {
        Object value = args.opt(key);
        if (!(value instanceof Integer || value instanceof Long) || ((Number)value).longValue() <= 0 || ((Number)value).longValue() > max)
            throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        return ((Number)value).longValue();
    }

    /** Exact decision bound to frozen arguments for every provider-enforced UI confirmation voucher. */
    public static String phoneApprovalDecision(JSONObject params) {
        if (params == null) return null;
        String sms = smsDecision(params);
        if (sms != null) return sms;
        String tool = params.optString("tool");
        JSONObject args = params.optJSONObject("arguments");
        if (args == null) return null;
        String action = args.optString("action");
        if (matchesTool(tool, "calls") && action.equals("place_call")) {
            if (args.has("callId") || !(args.opt("number") instanceof String number)
                    || !(args.opt("contactName") instanceof String name)) throw new IllegalArgumentException("CALLS_CONFIRMATION_REQUIRED");
            return SensitiveActionConfirmation.callPlaceDecision(number, name);
        }
        if (matchesTool(tool, "sms") && action.equals("send_mms")) {
            if (args.has("contactId") || args.has("threadId") || !(args.opt("address") instanceof String address)
                    || !(args.opt("body") instanceof String body) || !(args.opt("attachmentSha256") instanceof String digest)
                    || !(args.opt("mediaId") instanceof Integer || args.opt("mediaId") instanceof Long))
                throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
            return SensitiveActionConfirmation.smsMmsDecision(address, body, ((Number) args.opt("mediaId")).longValue(), digest);
        }
        if (matchesTool(tool, "camera") && action.equals("record_video")) {
            Object duration = args.opt("durationSeconds");
            if (!(args.opt("lens") instanceof String lens) || !(args.opt("saveTo") instanceof String saveTo)
                    || !(args.opt("withAudio") instanceof Boolean withAudio) || !(duration instanceof Integer || duration instanceof Long)
                    || ((Number) duration).longValue() < 1 || ((Number) duration).longValue() > 60)
                throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
            return SensitiveActionConfirmation.cameraRecordVideoDecision(lens, ((Number) duration).intValue(), withAudio, saveTo);
        }
        if (matchesTool(tool, "quick_actions") && (action.equals("screen_record_start") || action.equals("wallpaper_set")))
            return quickActionDecision(action, args);
        if (matchesTool(tool, "recorder") && "start".equals(action)) {
            if (!(args.opt("title") instanceof String title)) throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
            Object duration = args.opt("maxDurationSeconds");
            if (!(duration instanceof Integer || duration instanceof Long)) throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
            long seconds = ((Number) duration).longValue();
            if (seconds < 1 || seconds > 3600) throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
            return SensitiveActionConfirmation.recorderStartDecision(title, (int) seconds);
        }
        if (matchesTool(tool, "camera") && "capture_photo".equals(action)) {
            if (!(args.opt("lens") instanceof String lens) || !(args.opt("flashMode") instanceof String flashMode)
                    || !(args.opt("saveTo") instanceof String saveTo)) {
                throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
            }
            return SensitiveActionConfirmation.cameraCaptureDecision(lens, flashMode, saveTo);
        }
        if (matchesTool(tool, "backup") && action.equals("trigger_backup")) {
            if (!(args.opt("scope") instanceof String scope) || !(args.opt("activeTransport") instanceof String transport))
                throw new IllegalArgumentException("BACKUP_CONFIRMATION_REQUIRED");
            return SensitiveActionConfirmation.backupTriggerDecision(scope, transport);
        }
        if (matchesTool(tool, "apps") && (action.equals("set_permission") || action.equals("revoke_permission"))) {
            String target = args.optString("target");
            return SensitiveActionConfirmation.appsPermissionDecision(action, args.optString("packageName"), target,
                    args.optString(target.equals("taku") ? "scope" : "permission"), args.optString("state"), args.optString("appIdentity"));
        }
        if (matchesTool(tool, "notifications")) {
            if ("dismiss".equals(action)) {
                return SensitiveActionConfirmation.notificationDismissDecision(
                        notificationHandle(args), notificationGeneration(args));
            }
            if ("act".equals(action)) {
                return SensitiveActionConfirmation.notificationActDecision(
                        notificationHandle(args), notificationGeneration(args),
                        notificationActionIndex(args), notificationActionTitle(args));
            }
            if ("reply".equals(action)) {
                if (!(args.opt("text") instanceof String text)) throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
                return SensitiveActionConfirmation.notificationReplyDecision(
                        notificationHandle(args), notificationGeneration(args),
                        notificationActionIndex(args), notificationActionTitle(args), text);
            }
        }
        return null;
    }

    private static String notificationHandle(JSONObject args) {
        if (!(args.opt("key") instanceof String key) || key.isBlank()) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        return key;
    }

    private static long notificationGeneration(JSONObject args) {
        Object value = args.opt("generation");
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() <= 0) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        return ((Number) value).longValue();
    }

    private static int notificationActionIndex(JSONObject args) {
        Object value = args.opt("actionIndex");
        if (!(value instanceof Integer || value instanceof Long)) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        long index = ((Number) value).longValue();
        if (index < 0 || index > Integer.MAX_VALUE) throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        return (int) index;
    }

    private static String notificationActionTitle(JSONObject args) {
        if (!(args.opt("actionTitle") instanceof String title)) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        return title;
    }

    public static synchronized String issue(String key, String threadId, String turnId, String decision) {
        if (key == null || key.isBlank() || decision == null || decision.isBlank()) {
            throw new IllegalArgumentException("key and decision required");
        }
        long now = System.nanoTime();
        LinkedHashMap<String, Entry> bucket = bucketFor(threadId);
        pruneExpired(bucket, now);
        byte[] raw = new byte[32];
        RNG.nextBytes(raw);
        String token = toHex(raw);
        while (bucket.size() >= MAX_LIVE) {
            Iterator<String> oldest = bucket.keySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
        }
        bucket.put(key, new Entry(
                threadId == null ? "" : threadId,
                turnId == null ? "" : turnId,
                decision,
                token.getBytes(StandardCharsets.UTF_8),
                now + TTL_NANOS));
        return token;
    }

    public static synchronized boolean consume(
            String key, String threadId, String turnId, String decision, String voucher) {
        long now = System.nanoTime();
        LinkedHashMap<String, Entry> bucket = bucketFor(threadId);
        pruneExpired(bucket, now);
        if (key == null || key.isEmpty() || decision == null || decision.isEmpty()
                || voucher == null || voucher.isEmpty()) {
            return false;
        }
        Entry entry = bucket.get(key);
        if (entry == null) return false;
        String t = threadId == null ? "" : threadId;
        String turn = turnId == null ? "" : turnId;
        if (!entry.threadId.equals(t) || !entry.turnId.equals(turn) || !entry.decision.equals(decision)) {
            return false;
        }
        byte[] supplied = voucher.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(entry.tokenUtf8, supplied)) {
            return false;
        }
        bucket.remove(key);
        return true;
    }

    private static void pruneExpired(LinkedHashMap<String, Entry> bucket, long now) {
        Iterator<Map.Entry<String, Entry>> it = bucket.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAtNanos <= now) it.remove();
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 15, 16))
                    .append(Character.forDigit(b & 15, 16));
        }
        return sb.toString();
    }
}
