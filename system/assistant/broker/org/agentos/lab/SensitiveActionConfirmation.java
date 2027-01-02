package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shared canonical SHA-256 bindings for UI-minted, single-use native approvals. */
public final class SensitiveActionConfirmation {
    private static final Set<String> LENSES = Set.of("back", "front");
    private static final Set<String> FLASH_MODES = Set.of("auto", "on", "off");
    private static final Set<String> SAVE_DESTINATIONS = Set.of("camera", "taku");

    public static final String SCREEN_RECORD_FOLDER = "Movies/ScreenRecordings/";

    public static String screenRecordStartDecision(String title, int maxDurationSeconds, boolean withAudio, String folder) {
        if (title == null || title.isBlank() || title.length() > 100 || title.indexOf('\0') >= 0 || maxDurationSeconds < 1 || maxDurationSeconds > 180
                || withAudio || !SCREEN_RECORD_FOLDER.equals(folder))
            throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        return "quick_actions:screen_record_start:" + sha256(title + "\0" + maxDurationSeconds + "\0" + withAudio + "\0" + folder);
    }

    public static String wallpaperSetDecision(long mediaId, String target, String imageSha256, String volume, long generation,
                                               String path, String name, String mime, int width, int height) {
        if (mediaId <= 0 || target == null || !Set.of("home", "lock", "both").contains(target)
                || imageSha256 == null || !imageSha256.matches("[a-f0-9]{64}") || generation <= 0 || width <= 0 || height <= 0
                || volume == null || volume.isBlank() || volume.indexOf('\0') >= 0 || name == null || name.isBlank() || name.indexOf('\0') >= 0
                || path == null || path.isBlank() || path.indexOf('\0') >= 0
                || mime == null || !mime.startsWith("image/") || mime.indexOf('\0') >= 0)
            throw new IllegalArgumentException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
        return "quick_actions:wallpaper_set:" + sha256(mediaId + "\0" + target + "\0" + imageSha256 + "\0" + volume
                + "\0" + generation + "\0" + path + "\0" + name + "\0" + mime + "\0" + width + "\0" + height);
    }

    /**
     * Whether an event bus request can let turns do more than before, so the user's tap comes with a
     * voucher: confirming a wake, preauthorizing a binding or naming its permission mode. Whether it does
     * depends on the binding, and the bus decides that.
     */
    public static boolean eventGrant(String action, JSONObject args) {
        return switch (action) {
            case "confirm" -> true;
            case "authorize", "set" -> "preauthorized".equals(args.optString("authorization")) || args.has("permissionMode");
            default -> false;
        };
    }

    public static String eventGrantKey(JSONObject args) {
        return "event:" + args.optString("taskId", args.optString("id", args.optString("threadId")));
    }

    /** Binds a grant to every argument the user's tap sent, in any key order. */
    public static String eventGrantDecision(String action, JSONObject args) {
        return "events:" + action + ":" + sha256(sorted(args));
    }

    private static String sorted(Object value) {
        if (value instanceof JSONObject object) {
            StringBuilder out = new StringBuilder("{");
            java.util.TreeSet<String> keys = new java.util.TreeSet<>();
            for (java.util.Iterator<String> it = object.keys(); it.hasNext(); ) keys.add(it.next());
            for (String key : keys) out.append(JSONObject.quote(key)).append(':').append(sorted(object.opt(key))).append(',');
            return out.append('}').toString();
        }
        if (value instanceof JSONArray array) {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < array.length(); i++) out.append(sorted(array.opt(i))).append(',');
            return out.append(']').toString();
        }
        return value instanceof String text ? JSONObject.quote(text) : String.valueOf(value);
    }

    public static String recorderStartDecision(String title, int maxDurationSeconds) {
        if (title == null || title.length() > 100 || maxDurationSeconds < 1 || maxDurationSeconds > 3600) {
            throw new IllegalArgumentException("RECORDER_CONFIRMATION_REQUIRED");
        }
        return "recorder:start:" + sha256(title + "\0" + maxDurationSeconds);
    }

    public static String cameraCaptureDecision(String lens, String flashMode, String saveTo) {
        if (lens == null || !LENSES.contains(lens)
                || flashMode == null || !FLASH_MODES.contains(flashMode)
                || saveTo == null || !SAVE_DESTINATIONS.contains(saveTo)) {
            throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
        }
        return "camera:capture_photo:" + sha256(lens + "\0" + flashMode + "\0" + saveTo);
    }

    public static String cameraRecordVideoDecision(String lens, int durationSeconds, boolean withAudio, String saveTo) {
        if (lens == null || !LENSES.contains(lens) || durationSeconds < 1 || durationSeconds > 60
                || saveTo == null || !SAVE_DESTINATIONS.contains(saveTo))
            throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
        return "camera:record_video:" + sha256(lens + "\0" + durationSeconds + "\0" + withAudio + "\0" + saveTo);
    }

    public static String callPlaceDecision(String number, String contactName) {
        if (number == null || !number.matches("\\+?[0-9]{1,32}") || contactName == null || contactName.length() > 1000
                || contactName.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw new IllegalArgumentException("CALLS_CONFIRMATION_REQUIRED");
        return "calls:place_call:" + sha256(number + "\0" + contactName);
    }

    public static String smsMmsDecision(String address, String body, long mediaId, String attachmentSha256) {
        if (mediaId <= 0 || attachmentSha256 == null || !attachmentSha256.matches("[a-f0-9]{64}")
                || !SmsConfirmation.address(address).equals(address) || !SmsConfirmation.mmsBody(body).equals(body))
            throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        return "sms:send_mms:" + sha256(address + "\0" + body + "\0" + mediaId + "\0" + attachmentSha256);
    }

    public static String notificationDismissDecision(String handle, long generation) {
        requireHandle(handle, generation);
        return "notifications:dismiss:" + sha256(handle + "\0" + generation);
    }

    public static String notificationActDecision(String handle, long generation, int actionIndex, String actionTitle) {
        requireHandle(handle, generation);
        if (actionIndex < 0 || actionTitle == null || actionTitle.length() > 2000 || actionTitle.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        return "notifications:act:" + sha256(handle + "\0" + generation + "\0" + actionIndex + "\0" + actionTitle);
    }

    public static String notificationReplyDecision(
            String handle, long generation, int actionIndex, String actionTitle, String replyText) {
        requireHandle(handle, generation);
        if (actionIndex < 0 || actionTitle == null || actionTitle.length() > 2000 || actionTitle.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        try { SmsConfirmation.body(replyText); }
        catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        if (replyText.codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT)) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
        return "notifications:reply:"
                + sha256(handle + "\0" + generation + "\0" + actionIndex + "\0" + actionTitle + "\0" + replyText);
    }

    public static String appsPermissionDecision(String action, String packageName, String target, String permissionOrScope,
                                                String state, String appIdentity) {
        if (action == null || !Set.of("set_permission", "revoke_permission").contains(action)
                || packageName == null || packageName.length() > 200
                || !packageName.matches("android|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
                || target == null || !Set.of("android", "taku").contains(target)
                || permissionOrScope == null || permissionOrScope.length() > 256
                || !permissionOrScope.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
                || state == null || !(target.equals("taku") ? Set.of("allow", "deny", "default") : Set.of("grant", "revoke")).contains(state)
                || target.equals("taku") && !Set.of("memory.read", "memory.write", "taku.control", "taku.agent.invoke").contains(permissionOrScope)
                || action.equals("revoke_permission") && !state.equals(target.equals("taku") ? "deny" : "revoke")
                || appIdentity == null || !appIdentity.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("APPS_CONFIRMATION_REQUIRED");
        return "apps:" + action + ":" + sha256(packageName + "\0" + target + "\0" + permissionOrScope + "\0" + state + "\0" + appIdentity);
    }

    public static String backupTriggerDecision(String scope, String activeTransport) {
        if (scope == null || !Set.of("all", "settings").contains(scope) || activeTransport == null
                || activeTransport.length() > 512 || !activeTransport.matches("[A-Za-z_][A-Za-z0-9_.]*(?:/[A-Za-z_.][A-Za-z0-9_.]*)?"))
            throw new IllegalArgumentException("BACKUP_CONFIRMATION_REQUIRED");
        return "backup:trigger_backup:" + sha256(scope + "\0" + activeTransport);
    }

    private static void requireHandle(String handle, long generation) {
        if (handle == null || handle.isBlank() || handle.length() > 128 || handle.indexOf('\0') >= 0 || generation <= 0) {
            throw new IllegalArgumentException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private SensitiveActionConfirmation() {}
}
