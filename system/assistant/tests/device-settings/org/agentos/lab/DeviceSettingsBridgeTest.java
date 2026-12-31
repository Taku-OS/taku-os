package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

public final class DeviceSettingsBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    public static void main(String[] args) throws Exception {
        Map<String, String> inputs = Map.of("status", "{\"section\":\"battery\"}", "set_display", "{\"brightness\":128}",
                "set_volume", "{\"stream\":\"alarm\",\"level\":0}", "set_dnd", "{\"mode\":\"none\"}", "set_connectivity", "{\"wifi\":false}");
        Map<String, String> methods = Map.of("status", "status", "set_display", "display/set", "set_volume", "volume/set", "set_dnd", "dnd/set", "set_connectivity", "connectivity/set");
        for (var entry : inputs.entrySet()) {
            MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("marker", "actual result"));
            JSONObject input = new JSONObject(entry.getValue()).put("action", entry.getKey());
            check(DeviceSettingsBridge.observation(input) == entry.getKey().equals("status"), "Only status is an observation");
            check(DeviceSettingsBridge.control(input).getString("marker").equals("actual result"), "Provider result preserved");
            check(input.has("action"), "Original arguments untouched");
            check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri",
                    "content://org.agentos.assistant.device-settings", "--method", methods.get(entry.getKey()), "--arg"}), "Exact provider method/active user");
            check(!new JSONObject(MemoryBridge.command[9]).has("action"), "Action stripped from provider payload");
        }
        for (String value : new String[]{"{\"action\":\"set_volume\",\"stream\":\"alarm\",\"level\":0}", "{\"action\":\"set_dnd\",\"mode\":\"none\"}",
                "{\"action\":\"set_connectivity\",\"wifi\":false}", "{\"action\":\"set_connectivity\",\"bluetooth\":false}",
                "{\"action\":\"set_connectivity\",\"airplaneMode\":true}", "{\"action\":\"set_connectivity\",\"wifi\":true,\"bluetooth\":false}"})
            check(DeviceSettingsBridge.requiresApproval(new JSONObject(value)), "Dangerous changes always require approval");
        for (String value : new String[]{"{\"action\":\"set_volume\",\"stream\":\"media\",\"level\":0}", "{\"action\":\"set_volume\",\"stream\":\"alarm\",\"level\":1}",
                "{\"action\":\"set_dnd\",\"mode\":\"priority\"}", "{\"action\":\"set_connectivity\",\"wifi\":true,\"bluetooth\":true}",
                "{\"action\":\"status\"}", "{\"action\":\"set_display\",\"brightness\":1}"})
            check(!DeviceSettingsBridge.requiresApproval(new JSONObject(value)), "Other changes use conversation policy");
        check(!DeviceSettingsBridge.observation(null) && !DeviceSettingsBridge.requiresApproval(null), "Null fails closed");
        check(!DeviceSettingsBridge.observation(new JSONObject().put("action", "unknown")), "Unknown not a read");
        for (String alias : new String[]{"device_settings", "taku_phone.device_settings", "taku_phone/device_settings", "taku_phone__device_settings"})
            check(OffDevicePolicy.contained(alias), "Exact contained alias " + alias);
        check(!OffDevicePolicy.contained("device_settings_fake"), "No prefix trust");
        for (String section : new String[]{"display", "volume", "dnd", "connectivity"}) {
            JSONObject input = new JSONObject(inputs.get("set_" + section)).put("action", "set_" + section);
            MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put(section, new JSONObject().put("marker", "authoritative current state")));
            String details = DeviceSettingsBridge.approvalDetails(input).toString();
            check(details.contains("authoritative current state") && details.contains("Requested") && details.contains(section), "Authoritative state and exact requested change");
            check(MemoryBridge.command[7].equals("status") && new JSONObject(MemoryBridge.command[9]).getString("section").equals(section), "Preview reads correct section");
            if (section.equals("connectivity")) check(details.contains("disconnect") && DeviceSettingsBridge.approvalReason(input).contains("disconnect"), "Connection loss visible");
            if (section.equals("volume")) check(details.contains("inaudible") && DeviceSettingsBridge.approvalReason(input).contains("alarm"), "Alarm warning");
            if (section.equals("dnd")) check(details.contains("including alarms"), "Total silence warning");
        }
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("connectivity", new JSONObject().put("airplaneMode", false)));
        check(DeviceSettingsBridge.approvalDetails(new JSONObject().put("action", "set_connectivity").put("airplaneMode", true)).toString().contains("unsupported"), "Airplane write limitation visible");
        JSONObject definition = DeviceSettingsBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("device_settings") && !schema.getBoolean("additionalProperties"), "Schema identity");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 6 && fields.getJSONObject("section").getJSONArray("enum").length() == 8, "Complete action and section schema");
        check(fields.getJSONObject("brightness").getInt("maximum") == 255 && fields.getJSONObject("screenTimeoutMs").getInt("minimum") == 15000, "Schema ranges");
        check(definition.getString("description").contains("SELinux") && definition.getString("description").contains("SETTINGS_WRITE_UNSUPPORTED"), "Authoritative path and platform limits documented");
        for (String mode : new String[]{"normal", "vibrate", "silent"}) {
            JSONObject input = new JSONObject().put("action", "set_ringer_mode").put("ringerMode", mode);
            check(DeviceSettingsBridge.requiresApproval(input) == mode.equals("silent"), "Silent requires notice; other modes follow conversation policy");
            MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("sound", new JSONObject().put("ringerMode", "normal")));
            String detail = DeviceSettingsBridge.approvalDetails(input).toString();
            check(detail.contains("normal") && detail.contains(mode) && detail.contains("Requested"), "Ringer approval current and requested values");
            DeviceSettingsBridge.control(input);
            check(MemoryBridge.command[7].equals("sound/set"), "Ringer writes routed to sound/set");
        }
        fails("INVALID_RINGER_MODE", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "set_ringer_mode").put("ringerMode", 1)));
        fails("INVALID_ARGUMENT", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "set_ringer_mode").put("ringerMode", "normal").put("mode", "none")));
        fails("SETTINGS_ACTION_UNSUPPORTED", () -> DeviceSettingsBridge.control(null));
        fails("SETTINGS_ACTION_UNSUPPORTED", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "unknown")));
        fails("INVALID_ARGUMENT", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "status").put("wifi", false)));
        fails("INVALID_ARGUMENT", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "set_display")));
        fails("INVALID_VOLUME_LEVEL", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "set_volume").put("stream", "alarm").put("level", "0")));
        fails("INVALID_VOLUME_LEVEL", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "set_volume").put("stream", "alarm")));
        fails("INVALID_STREAM", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "set_volume").put("level", 0)));
        fails("INVALID_ARGUMENT", () -> DeviceSettingsBridge.approvalDetails(new JSONObject().put("action", "set_connectivity").put("wifi", "false")));
        fails("REQUEST_TOO_LARGE", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "status").put("section", "x".repeat(32000))));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "SETTINGS_PERMISSION_DENIED");
        fails("SETTINGS_PERMISSION_DENIED", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "status")));
        fails("SETTINGS_PERMISSION_DENIED", () -> DeviceSettingsBridge.approvalDetails(new JSONObject().put("action", "set_connectivity").put("wifi", false)));
        MemoryBridge.result = null;
        fails("SETTINGS_SOURCE_UNAVAILABLE", () -> DeviceSettingsBridge.control(new JSONObject().put("action", "status")));
        System.out.println("DeviceSettingsBridgeTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static String[] command; static JSONObject result;
    static String command(String... args) { command = args; return "provider reply"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}
