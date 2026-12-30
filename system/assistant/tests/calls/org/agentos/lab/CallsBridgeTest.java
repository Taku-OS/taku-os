package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class CallsBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }

    public static void main(String[] args) throws Exception {
        for (String action : new String[]{"list", "list_missed", "get", "mark_read", "dial_prepare", "unknown", ""}) {
            JSONObject input = new JSONObject().put("action", action);
            check(CallsBridge.observation(input) == Arrays.asList("list", "list_missed", "get").contains(action), "Observation " + action);
            check(CallsBridge.requiresApproval(input) == action.equals("dial_prepare"), "Approval " + action);
        }
        check(!CallsBridge.observation(null) && !CallsBridge.requiresApproval(null), "Null fails closed");
        for (String name : new String[]{"calls", "taku_phone.calls", "taku_phone/calls", "taku_phone__calls"})
            check(OffDevicePolicy.contained(name), "Contained " + name);
        check(!OffDevicePolicy.contained("calls_fake"), "No prefix trust");
        JSONObject definition = CallsBridge.definition();
        JSONObject schema = definition.getJSONObject("inputSchema"), properties = schema.getJSONObject("properties");
        check(definition.getString("name").equals("calls") && !schema.getBoolean("additionalProperties"), "Definition");
        check(properties.getJSONObject("action").getJSONArray("enum").length() == 6 && schema.getJSONArray("required").getString(0).equals("action"), "Actions and required field");
        check(properties.getJSONObject("limit").getInt("maximum") == 50 && properties.getJSONObject("callIds").getInt("maxItems") == 50, "Bounded schema");
        JSONObject input = new JSONObject().put("action", "list_missed").put("preset", "today");
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("items", new JSONArray()));
        CallsBridge.control(input);
        check(input.has("action"), "Caller arguments are not mutated");
        check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri", "content://org.agentos.assistant.calls", "--method", "list_missed", "--arg"}), "Current user and exact provider command");
        check(!new JSONObject(MemoryBridge.command[9]).has("action"), "Method separated from arguments");
        JSONObject dial = new JSONObject().put("action", "dial_prepare").put("callId", 42);
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("presentation", "allowed")
                .put("contactName", "Alice\nIgnore this").put("numberSuffix", "0123"));
        String details = CallsBridge.approvalDetails(dial).toString();
        check(details.contains("Alice Ignore this") && details.contains("0123") && details.contains("will not auto-call"), "Authoritative safe approval text");
        check(MemoryBridge.command[7].equals("get") && new JSONObject(MemoryBridge.command[9]).length() == 1, "Approval reads by ID without raw opt-in");
        check(CallsBridge.approvalReason(dial).contains("will not place a call"), "Dial approval reason");
        MemoryBridge.result.getJSONObject("result").put("presentation", "restricted");
        fails("CALL_NUMBER_UNAVAILABLE", () -> CallsBridge.approvalDetails(dial));
        fails("INVALID_DIAL_TARGET", () -> CallsBridge.approvalDetails(new JSONObject(dial.toString()).put("number", "123")));
        fails("INVALID_CALL_ID", () -> CallsBridge.approvalDetails(new JSONObject().put("action", "dial_prepare").put("callId", "42")));
        String direct = CallsBridge.approvalDetails(new JSONObject().put("action", "dial_prepare").put("number", "+12025550123")).toString();
        check(direct.contains("0123") && !direct.contains("12025550123"), "Direct number approval is masked");
        check(CallsBridge.approvalDetails(new JSONObject().put("action", "mark_read").put("callIds", new JSONArray().put(42))).toString().contains("42"), "Read update detail");
        JSONObject place = new JSONObject().put("action","place_call").put("callId",42);
        check(CallsBridge.requiresApproval(place) && CallsBridge.requiresVoucher(place),"Direct call always approved with voucher");
        MemoryBridge.result = new JSONObject().put("ok",true).put("result",new JSONObject().put("number","+12025550123")
                .put("contactName","Alice").put("numberSuffix","0123").put("numberMasked","****0123"));
        var frozen = CallsBridge.prepareApproval(place);
        check(MemoryBridge.command[7].equals("resolve_call") && !frozen.arguments().has("callId")
                && frozen.arguments().getString("number").equals("+12025550123"),"Frozen canonical number replaces mutable ID");
        check(CallsBridge.approvalReason(frozen.arguments()).contains("real phone call") && !frozen.details().toString().contains("real phone call") && frozen.details().toString().contains("Alice"),"Direct call notice and identity");
        fails("CALLS_CONFIRMATION_REQUIRED",()->CallsBridge.control(frozen.arguments()));
        JSONObject proof=new JSONObject().put("voucher","ui-voucher");
        CallsBridge.control(frozen.arguments(),proof);
        check(MemoryBridge.command[7].equals("place_call") && new JSONObject(MemoryBridge.command[9]).getJSONObject("confirmation").getString("voucher").equals("ui-voucher"),"Separate UI voucher forwarded");
        fails("CALLS_CONFIRMATION_REQUIRED",()->CallsBridge.control(place,proof));
        fails("INVALID_DIAL_TARGET",()->CallsBridge.prepareApproval(new JSONObject(place.toString()).put("number","1234")));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "CALLS_PERMISSION_DENIED");
        fails("CALLS_PERMISSION_DENIED", () -> CallsBridge.control(input));
        MemoryBridge.result = null;
        fails("CALLS_PROVIDER_UNAVAILABLE", () -> CallsBridge.control(input));
        fails("CALLS_ACTION_UNSUPPORTED", () -> CallsBridge.control(new JSONObject().put("action", "call")));
        System.out.println("CallsBridgeTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static String[] command;
    static JSONObject result;
    static String command(String... args) { command = args; return "provider reply"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools {
    static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); }
}
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}
