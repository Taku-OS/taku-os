package org.agentos.assistant;

import java.util.Map;
import org.json.JSONObject;

public final class DeviceSettingsLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | SecurityException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static void valid(String method, Map<String, ?> input) { DeviceSettingsLogic.validate(method, input); checks++; }
    public static void main(String[] args) throws Exception {
        valid("status", Map.of());
        for (String section : new String[]{"all", "battery", "storage", "display", "volume", "sound", "dnd", "connectivity"}) valid("status", Map.of("section", section));
        fails("INVALID_SECTION", () -> valid("status", Map.of("section", "Battery")));
        fails("INVALID_SECTION", () -> valid("status", Map.of("section", false)));
        for (String method : new String[]{"status", "display/set", "volume/set", "sound/set", "dnd/set", "connectivity/set"})
            fails("INVALID_ARGUMENT", () -> valid(method, Map.of("unexpected", true)));
        for (String method : new String[]{"display/set", "volume/set", "sound/set", "dnd/set", "connectivity/set"}) fails("INVALID_ARGUMENT", () -> valid(method, Map.of()));
        fails("SETTINGS_ACTION_UNSUPPORTED", () -> valid(null, Map.of()));
        fails("SETTINGS_ACTION_UNSUPPORTED", () -> valid("set_display", Map.of()));
        valid("display/set", Map.of("brightness", 0, "brightnessMode", "manual", "autoRotate", false, "screenTimeoutMs", 15000));
        valid("display/set", Map.of("brightness", 255L, "brightnessMode", "auto", "autoRotate", true, "screenTimeoutMs", 1800000L));
        for (Object bad : new Object[]{-1, 256, 1.0, "128", false, JSONObject.NULL, Long.MAX_VALUE})
            fails("INVALID_BRIGHTNESS", () -> valid("display/set", Map.of("brightness", bad)));
        for (Object bad : new Object[]{14999, 1800001, 15000.0, "60000"}) fails("INVALID_TIMEOUT", () -> valid("display/set", Map.of("screenTimeoutMs", bad)));
        for (Object bad : new Object[]{0, "true", JSONObject.NULL}) {
            fails("INVALID_ARGUMENT", () -> valid("display/set", Map.of("autoRotate", bad)));
            fails("INVALID_ARGUMENT", () -> valid("connectivity/set", Map.of("wifi", bad)));
            fails("INVALID_ARGUMENT", () -> valid("connectivity/set", Map.of("bluetooth", bad)));
            fails("INVALID_ARGUMENT", () -> valid("connectivity/set", Map.of("airplaneMode", bad)));
        }
        fails("INVALID_ARGUMENT", () -> valid("display/set", Map.of("brightnessMode", "AUTO")));
        for (String stream : DeviceSettingsLogic.STREAMS) valid("volume/set", Map.of("stream", stream, "level", 0));
        fails("INVALID_STREAM", () -> valid("volume/set", Map.of("stream", "music", "level", 0)));
        fails("INVALID_STREAM", () -> valid("volume/set", Map.of("level", 0)));
        fails("INVALID_VOLUME_LEVEL", () -> valid("volume/set", Map.of("stream", "media")));
        for (Object bad : new Object[]{-1, 1.0, "0", JSONObject.NULL, Long.MAX_VALUE})
            fails("INVALID_VOLUME_LEVEL", () -> valid("volume/set", Map.of("stream", "media", "level", bad)));
        for (String mode : new String[]{"normal", "vibrate", "silent"}) valid("sound/set", Map.of("ringerMode", mode));
        for (Object bad : new Object[]{0, 1.0, "SILENT", "off", false, JSONObject.NULL})
            fails("INVALID_RINGER_MODE", () -> valid("sound/set", Map.of("ringerMode", bad)));
        for (String mode : new String[]{"off", "priority", "alarms", "none"}) valid("dnd/set", Map.of("mode", mode));
        fails("INVALID_DND_MODE", () -> valid("dnd/set", Map.of("mode", "total_silence")));
        valid("connectivity/set", Map.of("wifi", true, "bluetooth", false, "airplaneMode", true));
        check(NativeAppAccess.parseRequest(null, 32000).length() == 0, "Null request defaults to empty object");
        for (String bad : new String[]{"[1]", "{} extra", "{", "null"}) fails("INVALID_JSON", () -> NativeAppAccess.parseRequest(bad, 32000));
        fails("REQUEST_TOO_LARGE", () -> NativeAppAccess.parseRequest(" ".repeat(32001), 32000));
        for (int uid : new int[]{0, 1000, 2000, 10042}) { NativeAppAccess.enforceTrustedCaller(null, uid, "SETTINGS_PERMISSION_DENIED"); checks++; }
        for (int uid : new int[]{10000, 10001, 101000}) fails("SETTINGS_PERMISSION_DENIED", () -> NativeAppAccess.enforceTrustedCaller(null, uid, "SETTINGS_PERMISSION_DENIED"));
        System.out.println("DeviceSettingsLogicTest: " + checks + " checks passed");
    }
}
