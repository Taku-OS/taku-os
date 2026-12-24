package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public final class NotificationsBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject write(String action) {
        JSONObject args = new JSONObject().put("action", action).put("key", "n_0123456789abcdef0123456789abcdef");
        if (!action.equals("dismiss")) args.put("actionIndex", 2);
        if (action.equals("reply")) args.put("text", "  Hello Alice\n😀  ");
        return args;
    }
    private static JSONObject frozenWrite(String action) {
        JSONObject args = write(action).put("generation", 7);
        if (!action.equals("dismiss")) args.put("actionTitle", action.equals("reply") ? "Send reply" : "Mark read");
        return args;
    }
    private static JSONObject confirmation() {
        return new JSONObject().put("key", "card-1").put("threadId", "t-1").put("turnId", "turn-1").put("voucher", "ui-voucher");
    }
    private static JSONObject resolved(String action) {
        return new JSONObject().put("key", "n_0123456789abcdef0123456789abcdef").put("generation", 7)
                .put("packageName", "org.chat").put("appName", "Chat")
                .put("title", "Lunch plan").put("otpRedacted", false).put("clearable", true)
                .put("actionIndex", 2).put("actionTitle", action.equals("reply") ? "Send reply" : "Mark read")
                .put("hasReply", action.equals("reply")).put("isAiAction", false);
    }
    private static void response(JSONObject result) { MemoryBridge.result = new JSONObject().put("ok", true).put("result", result); }
    public static void main(String[] ignored) throws Exception {
        for (String action : new String[]{"status", "list", "get", "dismiss", "act", "reply", "resolve_action", "unknown", ""}) {
            JSONObject args = new JSONObject().put("action", action);
            check(NotificationsBridge.observation(args) == Set.of("status", "list", "get").contains(action), "Observation " + action);
            check(NotificationsBridge.requiresApproval(args) == Set.of("dismiss", "act", "reply").contains(action), "Mandatory approval " + action);
            check(NotificationsBridge.requiresVoucher(args) == Set.of("dismiss", "act", "reply").contains(action), "Mandatory voucher " + action);
        }
        check(!NotificationsBridge.observation(null) && !NotificationsBridge.requiresApproval(null), "Null fails closed");
        for (String tool : new String[]{"notifications", "taku_phone.notifications", "taku_phone/notifications", "taku_phone__notifications"})
            check(OffDevicePolicy.contained(tool), "Contained alias " + tool);
        check(!OffDevicePolicy.contained("notifications_fake"), "No prefix trust");
        JSONObject definition = NotificationsBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("notifications") && !schema.getBoolean("additionalProperties") && !fields.has("confirmation"), "No model approval credential");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 6, "Internal resolve_action not exposed as tool");
        check(fields.getJSONObject("key").getInt("maxLength") == 128, "Opaque handle bound");
        check(fields.getJSONObject("limit").getInt("maximum") == 50 && fields.getJSONObject("limit").getInt("default") == 20
                && fields.getJSONObject("text").getInt("maxLength") == 1000, "Bounded schema");
        check(fields.getJSONObject("includeOngoing").getBoolean("default") && !fields.getJSONObject("includeGroupSummary").getBoolean("default"), "Filter defaults");
        response(new JSONObject().put("items", new JSONArray()));
        JSONObject read = new JSONObject().put("action", "list").put("query", "Alice").put("limit", 20);
        NotificationsBridge.control(read);
        check(read.has("action") && Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10",
                "--uri", "content://org.agentos.assistant.notifications", "--method", "list", "--arg"}), "Current Android user, authoritative provider");
        check(!new JSONObject(MemoryBridge.command[9]).has("action"), "Method not forwarded as argument");
        for (String action : new String[]{"dismiss", "act", "reply"}) {
            response(resolved(action));
            JSONObject args = write(action);
            if (action.equals("reply")) args.put("text", "😀".repeat(490) + " END\n ");
            String original = args.toString();
            NotificationsBridge.Approval approval = NotificationsBridge.prepareApproval(args);
            check(MemoryBridge.command[7].equals("resolve_action"), "Pre-approval resolves authoritative metadata");
            check(approval.details().toString().contains("Chat") && approval.details().toString().contains("Lunch plan"), "App and title shown");
            if (!action.equals("dismiss")) check(approval.details().toString().contains(resolved(action).getString("actionTitle")), "Exact button label shown");
            if (action.equals("reply")) check(approval.details().getString(3).equals("Full reply text:\n" + args.getString("text")), "Entire reply shown without trimming or truncation");
            check(args.toString().equals(original) && approval.arguments().getLong("generation") == 7, "Preparation leaves original unchanged and pins generation");
            if (!action.equals("dismiss")) check(approval.arguments().getString("actionTitle").equals(resolved(action).getString("actionTitle")), "Action title frozen");
            args.put("action", "act").put("key", "evil").put("actionIndex", 99).put("text", "evil");
            check(approval.arguments().getString("key").equals("n_0123456789abcdef0123456789abcdef"), "Handle frozen independently");
            fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsBridge.control(approval.arguments()));
            NotificationsBridge.control(approval.arguments(), confirmation());
            JSONObject sent = new JSONObject(MemoryBridge.command[9]);
            check(MemoryBridge.command[7].equals(action) && sent.getString("key").equals("n_0123456789abcdef0123456789abcdef")
                    && sent.getLong("generation") == 7 && sent.getJSONObject("confirmation").getString("voucher").equals("ui-voucher")
                    && !sent.toString().contains("evil"), "Only approved arguments with UI confirmation execute");
        }
        JSONObject args = write("reply");
        response(resolved("reply"));
        MemoryBridge.duringCall = () -> args.put("text", "changed during resolution").put("key", "changed");
        var frozen = NotificationsBridge.prepareApproval(args);
        check(frozen.arguments().getString("text").equals("  Hello Alice\n😀  ")
                && frozen.arguments().getString("key").equals("n_0123456789abcdef0123456789abcdef"), "Snapshot taken before provider call");
        response(resolved("dismiss").put("otpRedacted", true).put("title", "must never be shown"));
        var redacted = NotificationsBridge.prepareApproval(write("dismiss"));
        check(redacted.details().toString().contains("redacted") && !redacted.details().toString().contains("must never"), "Secret dismissal card has no content");
        response(resolved("act").put("otpRedacted", true));
        fails("NOTIFICATION_OTP_REDACTED", () -> NotificationsBridge.prepareApproval(write("act")));
        response(resolved("dismiss").put("clearable", false));
        fails("NOTIFICATION_NOT_CLEARABLE", () -> NotificationsBridge.prepareApproval(write("dismiss")));
        response(resolved("act").put("isAiAction", true));
        fails("ACTION_IS_AI_ACTION", () -> NotificationsBridge.prepareApproval(write("act")));
        response(resolved("act").put("hasReply", true));
        fails("ACTION_REQUIRES_REPLY", () -> NotificationsBridge.prepareApproval(write("act")));
        response(resolved("reply").put("hasReply", false));
        fails("ACTION_NOT_REPLYABLE", () -> NotificationsBridge.prepareApproval(write("reply")));
        response(resolved("act").put("key", "wrong"));
        fails("NOTIFICATIONS_PROVIDER_ERROR", () -> NotificationsBridge.prepareApproval(write("act")));
        response(resolved("act").put("generation", 0));
        fails("NOTIFICATIONS_PROVIDER_ERROR", () -> NotificationsBridge.prepareApproval(write("act")));
        response(resolved("act").put("actionIndex", 9));
        fails("NOTIFICATIONS_PROVIDER_ERROR", () -> NotificationsBridge.prepareApproval(write("act")));
        response(resolved("act").put("actionTitle", "x".repeat(2000)));
        fails("TOO_LARGE_TO_CONFIRM", () -> NotificationsBridge.prepareApproval(write("act")));
        for (String error : new String[]{"NOTIFICATION_NOT_FOUND", "NOTIFICATION_CHANGED", "ACTION_NOT_INVOCABLE", "ACTION_CANCELED", "NOTIFICATION_ACCESS_DISABLED", "NOTIFICATION_LISTENER_DISCONNECTED"}) {
            MemoryBridge.result = new JSONObject().put("ok", false).put("code", error);
            fails(error, () -> NotificationsBridge.control(frozenWrite("act"), confirmation()));
            fails(error, () -> NotificationsBridge.prepareApproval(write("act")));
        }
        MemoryBridge.result = null;
        fails("NOTIFICATIONS_PROVIDER_UNAVAILABLE", () -> NotificationsBridge.control(read));
        MemoryBridge.command = null;
        for (Object text : new Object[]{"", " \u00a0", "x".repeat(1001), "\0hello", "hello\u202e", "\ud800", "x\udb40\udc01y", 123})
            fails("INVALID_REPLY_TEXT", () -> NotificationsBridge.prepareApproval(write("reply").put("text", text)));
        for (Object index : new Object[]{-1, 1.5, "2", Long.MAX_VALUE, JSONObject.NULL})
            fails("INVALID_ACTION_INDEX", () -> NotificationsBridge.prepareApproval(write("act").put("actionIndex", index)));
        fails("INVALID_KEY", () -> NotificationsBridge.prepareApproval(write("dismiss").put("key", "")));
        fails("INVALID_ARGUMENT", () -> NotificationsBridge.prepareApproval(write("reply").put("approved", true)));
        fails("INVALID_ARGUMENT", () -> NotificationsBridge.prepareApproval(write("dismiss").put("generation", 7)));
        fails("INVALID_ARGUMENT", () -> NotificationsBridge.prepareApproval(write("act").put("actionTitle", "Spoofed")));
        fails("INVALID_ARGUMENT", () -> NotificationsBridge.prepareApproval(write("dismiss").put("text", "not used")));
        fails("NOTIFICATIONS_CONFIRMATION_REQUIRED", () -> NotificationsBridge.control(write("dismiss"), confirmation()));
        fails("NOTIFICATIONS_ACTION_UNSUPPORTED", () -> NotificationsBridge.prepareApproval(new JSONObject().put("action", "status")));
        fails("NOTIFICATIONS_ACTION_UNSUPPORTED", () -> NotificationsBridge.control(new JSONObject().put("action", "resolve_action")));
        fails("NOTIFICATIONS_ACTION_UNSUPPORTED", () -> NotificationsBridge.control(null));
        check(MemoryBridge.command == null, "Invalid writes rejected before provider execution");
        System.out.println("NotificationsBridgeTest: " + checks + " checks passed");
    }
}
final class MemoryBridge {
    static String[] command; static JSONObject result; static Runnable duringCall;
    static String command(String... args) {
        command = args;
        Runnable hook = duringCall; duringCall = null; if (hook != null) hook.run();
        return "provider reply";
    }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}
