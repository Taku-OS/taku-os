package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ClockBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }

    public static void main(String[] args) throws Exception {
        JSONObject pending = new JSONObject().put("pending", true).put("operationId", "alarm-op");
        int[] polls = {0};
        JSONObject complete = NativeProviderCall.await(pending, (method, ticket) -> {
            check("operation/status".equals(method) && ticket.length() == 1 && "alarm-op".equals(ticket.getString("operationId")),
                    "Poll ticket only, never resubmit a write");
            return ++polls[0] == 1 ? pending : new JSONObject().put("alarmId", 42);
        });
        check(complete.getLong("alarmId") == 42 && polls[0] == 2, "Broker only exposes verified result");
        Map<String, String> methods = Map.of("list_alarms", "alarms/list", "get_alarm", "alarms/get", "next_alarm", "alarms/next",
                "create_alarm", "alarms/create", "update_alarm", "alarms/update", "toggle_alarm", "alarms/toggle",
                "delete_alarm", "alarms/delete", "set_timer", "timer/set", "dismiss_timer", "timer/dismiss");
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("marker", "real result"));
        for (var entry : methods.entrySet()) {
            JSONObject input = new JSONObject().put("action", entry.getKey()).put("alarmId", 42);
            check(ClockBridge.observation(input) == Arrays.asList("list_alarms", "get_alarm", "next_alarm").contains(entry.getKey()), "Observation " + entry.getKey());
            check(ClockBridge.requiresApproval(input) == entry.getKey().equals("delete_alarm"), "Mandatory approval " + entry.getKey());
            check(ClockBridge.control(input).getString("marker").equals("real result"), "Provider result preserved");
            check(input.has("action"), "Arguments remain untouched");
            check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri",
                    "content://org.agentos.assistant.clock", "--method", entry.getValue(), "--arg"}), "Exact method/current-user CLI " + entry.getKey());
            JSONObject sent = new JSONObject(MemoryBridge.command[9]);
            check(sent.getInt("alarmId") == 42 && !sent.has("action"), "Clean provider payload");
        }
        check(!ClockBridge.observation(null) && !ClockBridge.requiresApproval(null), "Null fails closed");
        check(!ClockBridge.observation(new JSONObject().put("action", "unknown")), "Unknown is not a read");
        for (String name : new String[]{"clock", "taku_phone.clock", "taku_phone/clock", "taku_phone__clock"})
            check(OffDevicePolicy.contained(name), "Contained exact alias " + name);
        check(!OffDevicePolicy.contained("clock_fake"), "No prefix trust");
        JSONObject definition = ClockBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("clock") && !schema.getBoolean("additionalProperties"), "Definition");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 9, "Nine actions");
        check(fields.getJSONObject("hour").getInt("maximum") == 23 && fields.getJSONObject("minutes").getInt("maximum") == 59
                && fields.getJSONObject("durationSeconds").getInt("maximum") == 86400 && fields.getJSONObject("label").getInt("maxLength") == 200, "Bounded schema");
        check(definition.getString("description").contains("NEVER open the Clock UI") && definition.getString("description").contains("no active timer list"), "Required routing and honest timer limitation");
        JSONObject current = new JSONObject().put("alarmId", 42).put("time", "07:30").put("days", new JSONArray().put("mon").put("fri"))
                .put("label", "Wake\n\u202eup").put("enabled", true).put("vibrate", false);
        MemoryBridge.result.put("result", current);
        for (String action : new String[]{"delete_alarm", "toggle_alarm", "update_alarm"}) {
            JSONObject input = new JSONObject().put("action", action).put("alarmId", 42).put("enabled", false).put("label", "");
            String details = ClockBridge.approvalDetails(input).toString();
            check(details.contains("07:30") && details.contains("mon") && details.contains("fri") && details.contains("Wake") && !details.contains("\u202e"), "Authoritative time/days/label, safe formatting");
            check(MemoryBridge.command[7].equals("alarms/get") && new JSONObject(MemoryBridge.command[9]).length() == 1, "Approval read strictly by ID");
            if (action.equals("delete_alarm")) check(details.contains("cancel its scheduled trigger"), "Deletion scope");
            else check(details.contains("Proposed") && details.contains("false"), "Proposed change visible");
        }
        MemoryBridge.command = null;
        String create = ClockBridge.approvalDetails(new JSONObject().put("action", "create_alarm").put("hour", 8).put("minutes", 0).put("days", new JSONArray())).toString();
        check(create.contains("hour") && create.contains("days") && MemoryBridge.command == null, "Create preview contains exact proposed fields");
        String timer = ClockBridge.approvalDetails(new JSONObject().put("action", "set_timer").put("durationSeconds", 90).put("label", "Tea")).toString();
        check(timer.contains("90") && timer.contains("Tea"), "Timer preview");
        check(ClockBridge.approvalDetails(new JSONObject().put("action", "dismiss_timer")).toString().contains("does not verify dismissal"), "Dismissal preview");
        fails("INVALID_ARGUMENT", () -> ClockBridge.approvalDetails(new JSONObject().put("action", "create_alarm")));
        fails("INVALID_ALARM_ID", () -> ClockBridge.approvalDetails(new JSONObject().put("action", "delete_alarm").put("alarmId", "42")));
        fails("TOO_LARGE_TO_CONFIRM", () -> ClockBridge.approvalDetails(new JSONObject().put("action", "create_alarm").put("label", "x".repeat(16000))));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "CLOCK_PERMISSION_DENIED");
        fails("CLOCK_PERMISSION_DENIED", () -> ClockBridge.control(new JSONObject().put("action", "list_alarms")));
        fails("CLOCK_PERMISSION_DENIED", () -> ClockBridge.approvalDetails(new JSONObject().put("action", "delete_alarm").put("alarmId", 42)));
        MemoryBridge.result = null;
        fails("CLOCK_SOURCE_UNAVAILABLE", () -> ClockBridge.control(new JSONObject().put("action", "list_alarms")));
        fails("CLOCK_ACTION_UNSUPPORTED", () -> ClockBridge.control(new JSONObject().put("action", "list_timers")));
        fails("CLOCK_ACTION_UNSUPPORTED", () -> ClockBridge.control(null));
        System.out.println("ClockBridgeTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static String[] command; static JSONObject result;
    static String command(String... args) { command = args; return "provider reply"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}
