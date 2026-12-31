package org.agentos.lab;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Native device settings; dangerous radio/alarm changes always need a confirmation card. */
final class DeviceSettingsBridge {
    private static final Map<String, String> METHODS = Map.of("status", "status", "set_display", "display/set",
            "set_volume", "volume/set", "set_ringer_mode", "sound/set", "set_dnd", "dnd/set", "set_connectivity", "connectivity/set");
    private static final Map<String, Set<String>> FIELDS = Map.of("status", Set.of("section"),
            "set_display", Set.of("brightness", "brightnessMode", "autoRotate", "screenTimeoutMs"),
            "set_ringer_mode", Set.of("ringerMode"), "set_volume", Set.of("stream", "level"), "set_dnd", Set.of("mode"),
            "set_connectivity", Set.of("wifi", "bluetooth", "airplaneMode"));

    static boolean observation(JSONObject args) { return args != null && "status".equals(args.opt("action")); }
    static boolean requiresApproval(JSONObject args) {
        if (args == null) return false;
        return switch (args.optString("action")) {
            case "set_volume" -> "alarm".equals(args.opt("stream")) && args.opt("level") instanceof Number n && n.doubleValue() == 0;
            case "set_ringer_mode" -> "silent".equals(args.opt("ringerMode"));
            case "set_dnd" -> "none".equals(args.opt("mode"));
            case "set_connectivity" -> Boolean.FALSE.equals(args.opt("wifi")) || Boolean.FALSE.equals(args.opt("bluetooth"))
                    || Boolean.TRUE.equals(args.opt("airplaneMode"));
            default -> false;
        };
    }
    static String approvalReason(JSONObject args) {
        if (requiresApproval(args)) return switch (args.optString("action")) {
            case "set_volume" -> "Allow silencing alarm volume?";
            case "set_ringer_mode" -> "Allow silencing the ringer? This can also affect Do Not Disturb.";
            case "set_dnd" -> "Allow total silence, including alarms?";
            default -> "Allow changing connectivity? This can disconnect the agent.";
        };
        return "Allow changing these device settings?";
    }

    /** Freeze only known primitive fields; service-dependent validation remains in the provider. */
    private static JSONObject payload(JSONObject input) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !METHODS.containsKey(action))
            throw new IOException("SETTINGS_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject result = new JSONObject();
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.equals("action")) continue;
            if (!FIELDS.get(action).contains(key)) throw new IOException("INVALID_ARGUMENT");
            Object value = input.get(key);
            boolean valid = switch (key) {
                case "brightness", "screenTimeoutMs", "level" -> value instanceof Integer || value instanceof Long;
                case "autoRotate", "wifi", "bluetooth", "airplaneMode" -> value instanceof Boolean;
                case "section" -> value instanceof String && List.of("all", "battery", "storage", "display", "volume", "sound", "dnd", "connectivity").contains(value);
                case "brightnessMode" -> value instanceof String && List.of("manual", "auto").contains(value);
                case "stream" -> value instanceof String && List.of("media", "ring", "alarm", "notification").contains(value);
                case "ringerMode" -> value instanceof String && List.of("normal", "vibrate", "silent").contains(value);
                case "mode" -> value instanceof String && List.of("off", "priority", "alarms", "none").contains(value);
                default -> false;
            };
            if (!valid) throw new IOException(invalidCode(key));
            result.put(key, value);
        }
        if (!action.equals("status") && result.length() == 0) throw new IOException("INVALID_ARGUMENT");
        if (action.equals("set_volume")) {
            if (!result.has("stream")) throw new IOException("INVALID_STREAM");
            if (!result.has("level")) throw new IOException("INVALID_VOLUME_LEVEL");
        }
        return result;
    }
    private static String invalidCode(String field) {
        return switch (field) {
            case "section" -> "INVALID_SECTION";
            case "brightness" -> "INVALID_BRIGHTNESS";
            case "screenTimeoutMs" -> "INVALID_TIMEOUT";
            case "stream" -> "INVALID_STREAM";
            case "level" -> "INVALID_VOLUME_LEVEL";
            case "ringerMode" -> "INVALID_RINGER_MODE";
            case "mode" -> "INVALID_DND_MODE";
            default -> "INVALID_ARGUMENT";
        };
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception {
        JSONObject proposed = payload(args);
        if (observation(args)) throw new IOException("SETTINGS_ACTION_UNSUPPORTED");
        String section = args.getString("action").equals("set_ringer_mode") ? "sound" : args.getString("action").substring(4);
        JSONObject current = callProvider("status", new JSONObject().put("section", section)).getJSONObject(section);
        JSONArray details = new JSONArray().put("Current " + section + ": " + current)
                .put("Requested " + section + ": " + proposed);
        if (section.equals("sound")) details.put("Ringer changes can affect Do Not Disturb according to Android policy. No ringtone preview is played.");
        if (section.equals("connectivity")) {
            details.put("Disabling Wi-Fi or Bluetooth can disconnect devices and the agent. Reconnection may require the phone's controls.");
            if (proposed.has("airplaneMode")) details.put("Airplane mode writes are unsupported; this entire request will be rejected without changing any radios.");
        }
        if (requiresApproval(args) && section.equals("volume")) details.put("Alarm volume will be zero. Scheduled alarms remain but may be inaudible.");
        if (requiresApproval(args) && section.equals("dnd")) details.put("Total silence suppresses interruptions including alarms. Alarm records remain unchanged.");
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS)
            throw new IOException("TOO_LARGE_TO_CONFIRM");
        return details;
    }
    static JSONObject control(JSONObject input) throws Exception {
        JSONObject args = payload(input);
        return callProvider(METHODS.get(input.getString("action")), args);
    }
    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        return NativeProviderCall.call("content://org.agentos.assistant.device-settings", method, args,
                "SETTINGS_SOURCE_UNAVAILABLE", "SETTINGS_PROVIDER_ERROR");
    }

    private static JSONObject choice(String... values) throws Exception {
        return new JSONObject().put("type", "string").put("enum", new JSONArray(values));
    }
    private static JSONObject integer(int min, int max) throws Exception {
        return new JSONObject().put("type", "integer").put("minimum", min).put("maximum", max);
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", choice("status", "set_display", "set_ringer_mode", "set_volume", "set_dnd", "set_connectivity"))
                .put("section", choice("all", "battery", "storage", "display", "volume", "sound", "dnd", "connectivity").put("default", "all"))
                .put("brightness", integer(0, 255)).put("brightnessMode", choice("manual", "auto"))
                .put("autoRotate", new JSONObject().put("type", "boolean")).put("screenTimeoutMs", integer(15_000, 1_800_000))
                .put("stream", choice("media", "ring", "alarm", "notification")).put("level", integer(0, Integer.MAX_VALUE))
                .put("ringerMode", choice("normal", "vibrate", "silent"))
                .put("mode", choice("off", "priority", "alarms", "none"));
        for (String field : List.of("wifi", "bluetooth", "airplaneMode")) fields.put(field, new JSONObject().put("type", "boolean"));
        return new JSONObject().put("type", "function").put("name", "device_settings")
                .put("description", "Read battery, /data storage, display, volume, sound/ringer mode, DND and connectivity from authoritative Android APIs. ALWAYS use this tool or its content provider for quick settings; worker-shell dumpsys/cmd service access is blocked by SELinux. NEVER guess from screenshots. status optionally selects section (default all), returns named section objects, and works read-only without approval. set_display needs at least one of brightness 0..255, brightnessMode manual/auto, autoRotate boolean, screenTimeoutMs 15000..1800000; brightness alone preserves mode, and readback includes both. set_volume requires stream and integer level within that stream's reported min/max; changes use no UI/sound flag. sound status includes silent/vibrate/normal/unknown, ringerModeCode and read-only default ringtone/notification/alarm titles (null when unset/unavailable); never previews audio. set_ringer_mode requires ringerMode normal/vibrate/silent and verifies readback; silent ALWAYS asks approval because Android may change DND, normal/vibrate use conversation policy. set_dnd requires off/priority/alarms/none. set_connectivity needs wifi and/or bluetooth booleans; verifies stable on/off for up to 3 seconds. airplaneMode is readable but ANY write returns SETTINGS_WRITE_UNSUPPORTED before other changes. Radio acceptance or turning_on/turning_off is never reported as completed. Alarm volume 0, DND none, Wi-Fi/Bluetooth off and airplaneMode true ALWAYS require native approval, even in full mode, showing authoritative current and requested state. Other writes ask in ask mode. All writes are blocked read-only; do not call confirm_action separately. SETTINGS_UPDATE_NOT_VERIFIED can mean partial changes or pending transitions: re-read before retrying. Bluetooth unknown means missing/inaccessible adapter, not off. Source/permission errors never imply empty/zero state.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private DeviceSettingsBridge() {}
}
