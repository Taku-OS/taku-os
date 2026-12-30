package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class SmsBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    public static void main(String[] args) throws Exception {
        for (String action : new String[]{"threads", "list", "search", "get", "draft_prepare", "send", "unknown", ""}) {
            JSONObject input = new JSONObject().put("action", action);
            check(SmsBridge.observation(input) == Arrays.asList("threads", "list", "search", "get").contains(action), "Observation " + action);
            check(SmsBridge.requiresApproval(input) == Arrays.asList("draft_prepare", "send").contains(action), "Approval " + action);
        }
        check(!SmsBridge.observation(null) && !SmsBridge.requiresApproval(null), "Null fails closed");
        for (String tool : new String[]{"sms", "taku_phone.sms", "taku_phone/sms", "taku_phone__sms"}) check(OffDevicePolicy.contained(tool), "Contained alias");
        check(!OffDevicePolicy.contained("sms_fake"), "No prefix trust");
        JSONObject definition = SmsBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("sms") && !schema.getBoolean("additionalProperties") && !fields.has("confirmation"), "No model-visible approval credential");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 7 && fields.getJSONObject("body").getInt("maxLength") == 1000, "Bounded schema");
        JSONObject input = new JSONObject().put("action", "list").put("query", "Alice");
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("items", new JSONArray()));
        SmsBridge.control(input);
        check(input.has("action") && Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri",
                "content://org.agentos.assistant.sms", "--method", "list", "--arg"}), "Authoritative CLI/current Android user");
        check(!new JSONObject(MemoryBridge.command[9]).has("action"), "Method removed from payload");
        String body = "😀".repeat(490) + " message END";
        MemoryBridge.result.put("result", new JSONObject().put("contactName", "Alice\n\u202eExample")
                .put("address", "+12025550123").put("addressSuffix", "0123").put("body", body));
        for (String action : new String[]{"draft_prepare", "send"}) {
            JSONObject write = new JSONObject().put("action", action).put("contactId", 42).put("body", body);
            var approval = SmsBridge.prepareApproval(write);
            check(approval.details().getString(1).equals("Full message body:\n" + body), "Full body shown without truncation");
            check(approval.details().toString().contains("0123") && approval.details().toString().contains("Alice")
                    && !approval.details().toString().contains("\u202e"), "Safe authoritative identity");
            check(approval.arguments().getString("address").equals("+12025550123") && !approval.arguments().has("contactId")
                    && write.has("contactId"), "Frozen exact recipient; caller arguments unchanged");
            check(MemoryBridge.command[7].equals("resolve_recipient"), "Read-only preflight");
            check(SmsBridge.approvalReason(write).contains(action.equals("send") ? "real SMS" : "will not send"), "Draft/send distinction");
        }
        fails("TOO_LARGE_TO_CONFIRM", () -> SmsBridge.prepareApproval(new JSONObject().put("action", "send").put("body", "x".repeat(1001))));
        fails("INVALID_SMS_BODY", () -> SmsBridge.prepareApproval(new JSONObject().put("action", "send").put("body", "\u202eunsafe")));
        JSONObject send = new JSONObject().put("action", "send").put("address", "+12025550123").put("body", "Hello")
                .put("confirmation", new JSONObject().put("voucher", "model-injected"));
        MemoryBridge.command = null;
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsBridge.control(send));
        check(MemoryBridge.command == null, "Missing UI voucher rejected before provider command");
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsBridge.control(send, new JSONObject()));
        JSONObject proof = new JSONObject().put("key", "card").put("threadId", "thread").put("turnId", "turn").put("voucher", "ui-voucher");
        SmsBridge.control(send, proof);
        JSONObject sent = new JSONObject(MemoryBridge.command[9]);
        check(sent.getJSONObject("confirmation").getString("voucher").equals("ui-voucher")
                && !sent.toString().contains("model-injected"), "Only separately supplied UI credential forwarded");
        JSONObject mms=new JSONObject().put("action","send_mms").put("contactId",42).put("mediaId",7);
        check(SmsBridge.requiresApproval(mms) && SmsBridge.sends(mms),"MMS mandatory native voucher");
        MemoryBridge.result=new JSONObject().put("ok",true).put("result",new JSONObject().put("address","+12025550123")
                .put("contactName","Alice").put("addressMasked","****0123").put("body","").put("mediaId",7)
                .put("attachmentSha256","a".repeat(64)).put("displayName","image.png").put("mimeType","image/png").put("sizeBytes",100).put("width",12).put("height",8));
        var mmsApproval=SmsBridge.prepareApproval(mms);
        check(MemoryBridge.command[7].equals("resolve_mms") && !mmsApproval.arguments().has("contactId") && mmsApproval.arguments().getString("body").isEmpty(),"MMS resolves selector, default empty caption");
        check(mmsApproval.details().toString().contains("image.png") && mmsApproval.details().toString().contains("SHA-256") && SmsBridge.approvalReason(mmsApproval.arguments()).contains("carrier MMS") && !mmsApproval.details().toString().contains("carrier MMS"),"Card shows exact attachment details and carrier notice");
        fails("SMS_CONFIRMATION_REQUIRED",()->SmsBridge.control(mmsApproval.arguments()));
        SmsBridge.control(mmsApproval.arguments(),proof);
        check(MemoryBridge.command[7].equals("send_mms") && new JSONObject(MemoryBridge.command[9]).getString("attachmentSha256").equals("a".repeat(64)),"Frozen attachment forwarded with voucher");
        fails("INVALID_MEDIA_ID",()->SmsBridge.prepareApproval(new JSONObject(mms.toString()).put("mediaId",0)));
        fails("INVALID_SMS_BODY",()->SmsBridge.prepareApproval(new JSONObject(mms.toString()).put("body","caption\ncontrol")));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "SMS_CONFIRMATION_REQUIRED");
        fails("SMS_CONFIRMATION_REQUIRED", () -> SmsBridge.control(send, proof));
        MemoryBridge.result.put("code", "SMS_PERMISSION_DENIED");
        fails("SMS_PERMISSION_DENIED", () -> SmsBridge.control(input));
        MemoryBridge.result = null;
        fails("SMS_PROVIDER_UNAVAILABLE", () -> SmsBridge.control(input));
        fails("SMS_ACTION_UNSUPPORTED", () -> SmsBridge.control(new JSONObject().put("action", "delete")));
        fails("SMS_ACTION_UNSUPPORTED", () -> SmsBridge.control(null));
        System.out.println("SmsBridgeTest: " + checks + " checks passed");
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
