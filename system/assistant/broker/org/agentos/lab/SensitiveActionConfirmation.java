package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Set;

/** Shared canonical SHA-256 bindings for UI-minted, single-use native approvals. */
public final class SensitiveActionConfirmation {
    private static final Set<String> LENSES = Set.of("back", "front");
    private static final Set<String> FLASH_MODES = Set.of("auto", "on", "off");
    private static final Set<String> SAVE_DESTINATIONS = Set.of("camera", "taku");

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
