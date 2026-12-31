package org.agentos.assistant;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict quick-setting arguments, independent of Android and JSON coercion. */
final class DeviceSettingsLogic {
    static final List<String> SECTIONS = List.of("battery", "storage", "display", "volume", "sound", "dnd", "connectivity");
    static final List<String> STREAMS = List.of("media", "ring", "alarm", "notification");
    static final Set<String> DISPLAY = Set.of("brightness", "brightnessMode", "autoRotate", "screenTimeoutMs");
    static final Set<String> CONNECTIVITY = Set.of("wifi", "bluetooth", "airplaneMode");
    static final Set<String> ERRORS = Set.of("SETTINGS_PERMISSION_DENIED", "SETTINGS_ACTION_UNSUPPORTED", "INVALID_JSON",
            "REQUEST_TOO_LARGE", "INVALID_SECTION", "INVALID_ARGUMENT", "INVALID_BRIGHTNESS", "INVALID_TIMEOUT",
            "INVALID_STREAM", "INVALID_VOLUME_LEVEL", "INVALID_DND_MODE", "INVALID_RINGER_MODE", "SETTINGS_WRITE_UNSUPPORTED",
            "SETTINGS_UPDATE_NOT_VERIFIED", "SETTINGS_SOURCE_UNAVAILABLE", "SETTINGS_PROVIDER_ERROR",
            "OPERATION_NOT_FOUND", "OPERATION_NOT_CANCELLABLE", "OPERATION_FAILED", "OPERATION_BUSY", "OPERATION_CANCELLED",
            "LOCATION_DISABLED", "LOCATION_PERMISSION_REQUIRED", "LOCATION_FIX_UNAVAILABLE", "LOCATION_FIX_STALE",
            "LOCATION_AREA_UNAVAILABLE", "LOCATION_GEOCODER_TIMEOUT", "LOCATION_UNAVAILABLE");

    static void validate(String method, Map<String, ?> input) {
        switch (method == null ? "" : method) {
            case "status" -> {
                keys(input, Set.of("section"), false);
                if (input.containsKey("section")) choice(input.get("section"),
                        List.of("all", "battery", "storage", "display", "volume", "sound", "dnd", "connectivity"), "INVALID_SECTION");
            }
            case "display/set" -> {
                keys(input, DISPLAY, true);
                if (input.containsKey("brightness")) integer(input.get("brightness"), 0, 255, "INVALID_BRIGHTNESS");
                if (input.containsKey("brightnessMode")) choice(input.get("brightnessMode"), List.of("manual", "auto"), "INVALID_ARGUMENT");
                if (input.containsKey("autoRotate")) flag(input.get("autoRotate"));
                if (input.containsKey("screenTimeoutMs")) integer(input.get("screenTimeoutMs"), 15_000, 1_800_000, "INVALID_TIMEOUT");
            }
            case "volume/set" -> {
                keys(input, Set.of("stream", "level"), true);
                choice(input.get("stream"), STREAMS, "INVALID_STREAM");
                integer(input.get("level"), 0, Integer.MAX_VALUE, "INVALID_VOLUME_LEVEL");
            }
            case "sound/set" -> {
                keys(input, Set.of("ringerMode"), true);
                choice(input.get("ringerMode"), List.of("normal", "vibrate", "silent"), "INVALID_RINGER_MODE");
            }
            case "dnd/set" -> {
                keys(input, Set.of("mode"), true);
                choice(input.get("mode"), List.of("off", "priority", "alarms", "none"), "INVALID_DND_MODE");
            }
            case "connectivity/set" -> {
                keys(input, CONNECTIVITY, true);
                input.values().forEach(DeviceSettingsLogic::flag);
            }
            default -> throw new IllegalArgumentException("SETTINGS_ACTION_UNSUPPORTED");
        }
    }

    static int integer(Object value, int min, int max, String code) {
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(code);
        long number = ((Number) value).longValue();
        if (number < min || number > max) throw new IllegalArgumentException(code);
        return (int) number;
    }
    private static void flag(Object value) {
        if (!(value instanceof Boolean)) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }
    private static void choice(Object value, List<String> choices, String code) {
        if (!(value instanceof String) || !choices.contains(value)) throw new IllegalArgumentException(code);
    }
    private static void keys(Map<String, ?> input, Set<String> allowed, boolean required) {
        if (required && input.isEmpty() || !allowed.containsAll(input.keySet())) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }
    private DeviceSettingsLogic() {}
}
