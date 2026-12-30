package org.agentos.assistant;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.agentos.lab.OneTimeCodeFilter;

/** Shared, Android-independent validation for the provider and broker. */
public final class QuickActionsLogic {
    public static final int MAX_TEXT = 16_384, MAX_IMAGE_BYTES = 33_554_432, MAX_DIMENSION = 16_384;
    public static final long MAX_VIDEO_BYTES = 512L * 1024 * 1024;
    public static final Set<String> IMAGE_FIELDS = Set.of("displayName", "width", "height", "imageSha256", "volumeName", "generationModified", "mimeType", "relativePath");
    public static final Set<String> READS = Set.of("screen_record_status", "clipboard_get", "wallpaper_get");
    public static final Set<String> SENSITIVE = Set.of("screen_record_start", "wallpaper_set");
    public static final Map<String, Set<String>> FIELDS = Map.of(
            "screenshot", Set.of(), "screen_record_status", Set.of(),
            "screen_record_start", Set.of("title", "maxDurationSeconds"), "screen_record_stop", Set.of("sessionId"),
            "clipboard_get", Set.of(), "clipboard_set", Set.of("text", "label", "sensitive"), "clipboard_clear", Set.of(),
            "wallpaper_get", Set.of(), "wallpaper_set", Set.of("mediaId", "target"));
    public static final Set<String> ERRORS = Set.of("OPERATION_BUSY", "OPERATION_NOT_FOUND", "OPERATION_NOT_CANCELLABLE",
            "OPERATION_TIMEOUT", "OPERATION_CANCELLED", "OPERATION_FAILED", "QUICK_ACTIONS_PERMISSION_DENIED", "QUICK_ACTIONS_PROVIDER_ERROR",
            "QUICK_ACTIONS_SOURCE_UNAVAILABLE", "QUICK_ACTIONS_ACTION_UNSUPPORTED", "QUICK_ACTIONS_CONFIRMATION_REQUIRED",
            "INVALID_ARGUMENT", "INVALID_JSON", "REQUEST_TOO_LARGE", "INVALID_TITLE", "INVALID_MAX_DURATION", "INVALID_SESSION_ID",
            "INVALID_TEXT", "INVALID_LABEL", "INVALID_MEDIA_ID", "INVALID_TARGET", "MEDIA_NOT_FOUND", "MEDIA_UNREADABLE",
            "MEDIA_CHANGED", "SCREENSHOT_FAILED", "SCREEN_RECORDING_ALREADY_ACTIVE", "NO_ACTIVE_RECORDING",
            "RECORDING_SESSION_MISMATCH", "RECORDING_FAILED", "RECORDING_FINALIZE_TIMEOUT", "RECORDING_FINALIZE_FAILED",
            "SCREEN_RECORD_SERVICE_UNAVAILABLE", "MEDIA_SAVE_FAILED", "MEDIA_SAVE_NOT_VERIFIED", "INVALID_STAGED_FILE",
            "CLIPBOARD_LOCKED", "CLIPBOARD_UPDATE_NOT_VERIFIED", "WALLPAPER_UNAVAILABLE", "WALLPAPER_UPDATE_NOT_VERIFIED", "ANDROID_USER_CHANGED");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)password|passwd|passphrase|pwd[\\s\\p{Z}]*[:=]|api[ _-]?key|access[ _-]?token|auth[ _-]?token|client[ _-]?secret|private[ _-]?key|"
            + "secret[\\s\\p{Z}]*[:=]|bearer[\\s\\p{Z}]+|密钥|密鑰|密码|密碼|-----BEGIN .*PRIVATE KEY|"
            + "(?:gh[pousr]_|github_pat_|xox[baprs]-|AIza|AKIA|sk-)[A-Za-z0-9_-]{8,}|eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

    public static Map<String, Object> arguments(String action, Map<String, Object> input, boolean frozen) {
        if (action == null || !FIELDS.containsKey(action)) throw invalid("QUICK_ACTIONS_ACTION_UNSUPPORTED");
        Map<String, Object> args = new LinkedHashMap<>(input);
        for (String key : args.keySet()) {
            boolean extra = frozen && (action.equals("screen_record_stop") && key.equals("title")
                    || action.equals("wallpaper_set") && IMAGE_FIELDS.contains(key)
                    || action.equals("screen_record_start") && Set.of("withAudio", "relativePath").contains(key));
            if (!FIELDS.get(action).contains(key) && !extra) throw invalid("INVALID_ARGUMENT");
        }
        if (action.equals("screen_record_start")) {
            if (args.containsKey("title")) text(args.get("title"), 100, "INVALID_TITLE");
            args.put("maxDurationSeconds", (int) integer(args.getOrDefault("maxDurationSeconds", 30), 1, 180, "INVALID_MAX_DURATION"));
        }
        if (args.containsKey("sessionId")) {
            String id = text(args.get("sessionId"), 128, "INVALID_SESSION_ID");
            if (id.isBlank() || id.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) throw invalid("INVALID_SESSION_ID");
        }
        if (action.equals("clipboard_set")) {
            if (text(args.get("text"), MAX_TEXT, "INVALID_TEXT").isEmpty()) throw invalid("INVALID_TEXT");
            args.put("label", text(args.getOrDefault("label", "Taku"), 100, "INVALID_LABEL"));
            Object sensitive = args.getOrDefault("sensitive", false);
            if (!(sensitive instanceof Boolean)) throw invalid("INVALID_ARGUMENT");
            args.put("sensitive", sensitive);
        }
        if (action.equals("wallpaper_set")) {
            args.put("mediaId", integer(args.get("mediaId"), 1, Long.MAX_VALUE, "INVALID_MEDIA_ID"));
            Object target = args.getOrDefault("target", "both");
            if (!(target instanceof String value) || !Set.of("home", "lock", "both").contains(value)) throw invalid("INVALID_TARGET");
            args.put("target", target);
            if (args.containsKey("imageSha256") && (!(args.get("imageSha256") instanceof String digest) || !digest.matches("[a-f0-9]{64}"))) throw invalid("INVALID_ARGUMENT");
        }
        return args;
    }
    public static String title(String raw, long now) {
        String value = raw == null ? "" : raw.replaceAll("[\\p{Cc}\\p{Cf}/\\\\]", " ")
                .replace("..", " ").replaceAll("[\\s\\p{Z}]+", " ").trim();
        value = truncate(value.replaceAll("[\"*:<>?|]", " ").replaceAll(" +", " "), 100).trim();
        // MediaStore uses a 255-byte filename, including the extension.
        while (value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 251)
            value = truncate(value, value.length() - 1).trim();
        return value.isEmpty() || value.equals(".") ? "ScreenRecording_" + now : value;
    }
    public static boolean secret(String text) {
        if (text == null) return false;
        // Fail closed on oversized, untrusted clips before regex analysis.
        if (text.length() > 65_536) return true;
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\p{Cf}\\u034f\\ufe00-\\ufe0f]", "");
        return OneTimeCodeFilter.matches(text) || SECRET.matcher(normalized).find()
                || normalized.strip().matches("\\p{Nd}(?:[\\s\\p{Z}-]*\\p{Nd}){3,7}")
                || normalized.strip().matches("(?=[A-Za-z0-9]{4,8}$)(?=.*[0-9])(?=.*[A-Za-z])[A-Za-z0-9]+");
    }
    public static String truncate(String value, int max) {
        if (value.length() <= max) return value;
        int end = max;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1)) && Character.isLowSurrogate(value.charAt(end))) end--;
        return value.substring(0, end);
    }
    public static String display(String value) {
        StringBuilder result = new StringBuilder();
        value.codePoints().forEach(c -> {
            int type = Character.getType(c);
            if (Character.isISOControl(c) || type == Character.FORMAT || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR)
                result.append(String.format(java.util.Locale.ROOT, "\\u%04x", c));
            else result.appendCodePoint(c);
        });
        return result.toString();
    }
    public static boolean png(byte[] bytes) {
        byte[] magic = {(byte)137, 80, 78, 71, 13, 10, 26, 10};
        if (bytes == null || bytes.length < 24 || bytes.length > MAX_IMAGE_BYTES) return false;
        for (int i = 0; i < magic.length; i++) if (bytes[i] != magic[i]) return false;
        return true;
    }
    public static boolean mp4(byte[] header, long length) {
        if (header == null || header.length < 12 || length < 24 || length > MAX_VIDEO_BYTES) return false;
        long box = 0; for (int i = 0; i < 4; i++) box = (box << 8) | (header[i] & 255);
        return box >= 16 && box <= length && header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p';
    }
    public static long integer(Object value, long min, long max, String code) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number)value).longValue() < min || ((Number)value).longValue() > max) throw invalid(code);
        return ((Number)value).longValue();
    }
    public static String text(Object value, int max, String code) {
        if (!(value instanceof String text) || text.length() > max || text.codePoints().anyMatch(c -> Character.getType(c) == Character.SURROGATE)) throw invalid(code);
        return text;
    }
    private static IllegalArgumentException invalid(String code) { return new IllegalArgumentException(code); }
    private QuickActionsLogic() {}
}
