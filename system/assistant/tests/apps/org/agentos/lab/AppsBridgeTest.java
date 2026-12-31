package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AppsBridgeTest {
    private static int checks;
    static final String ID = "a".repeat(64);
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    static JSONObject args(String action) { return new JSONObject().put("action", action).put("packageName", "com.example.app"); }
    static JSONObject change(String action, String target) {
        return args(action).put("target", target).put(target.equals("taku") ? "scope" : "permission", target.equals("taku") ? "memory.read" : "android.permission.CAMERA")
                .put("state", target.equals("taku") ? "deny" : "revoke");
    }
    public static void main(String[] ignored) throws Exception {
        check(AppsBridge.observation(new JSONObject()) && AppsBridge.observation(null), "Legacy observation only when action absent");
        for (String action : new String[]{"list", "details", "permissions", "launch", "set_permission", "revoke_permission", "", "bogus"}) {
            check(AppsBridge.observation(args(action)) == java.util.Set.of("list", "details", "permissions").contains(action), "Observation " + action);
            check(AppsBridge.requiresApproval(args(action)) == java.util.Set.of("set_permission", "revoke_permission").contains(action), "Mandatory permission approval " + action);
        }
        JSONObject legacy = new JSONObject().put("query", "微信").put("limit", 7);
        check(AppsBridge.control(legacy).similar(legacy) && PhoneAppCatalog.queries == 1 && MemoryBridge.calls == 0, "Legacy bypasses provider unchanged");
        JSONObject schema = AppsBridge.definition().getJSONObject("inputSchema"), props = schema.getJSONObject("properties");
        check(!schema.has("required") && !schema.getBoolean("additionalProperties"), "Action remains optional");
        check(!props.has("confirmation") && !props.has("appIdentity") && !props.has("launchActivity"), "Internal approval fields not exposed");
        check(props.getJSONObject("limit").getInt("maximum") == 100 && props.getJSONObject("offset").getInt("maximum") == 4096, "Explicit pagination bounds");
        for (String alias : new String[]{"apps", "taku_phone.apps", "taku_phone/apps", "taku_phone__apps"}) check(OffDevicePolicy.contained(alias), "Contained " + alias);
        AppsBridge.control(new JSONObject().put("action", "list").put("query", "应用"));
        check(Arrays.equals(Arrays.copyOf(MemoryBridge.last, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri", "content://org.agentos.assistant.apps", "--method", "list", "--arg"}), "Current-user provider");
        for (String action : new String[]{"launch", "set_permission", "revoke_permission"}) {
            for (String target : new String[]{"taku", "android"}) {
                JSONObject raw = action.equals("launch") ? args(action) : change(action, target);
                var approval = AppsBridge.prepareApproval(raw); JSONObject frozen = approval.arguments();
                check(!raw.has("appIdentity") && frozen.getString("appIdentity").equals(ID), "Freeze installation identity without changing input");
                check(approval.details().toString().contains("示例应用") && approval.details().toString().contains("com.example.app"), "Exact app details");
                if (action.equals("launch")) check(approval.details().toString().contains("com.example.app/.Main"), "Exact launch activity");
                else {
                    check(approval.details().toString().contains(target) && approval.details().toString().contains(target.equals("taku") ? "memory.read" : "android.permission.CAMERA"), "Exact permission details");
                    fails("APPS_CONFIRMATION_REQUIRED", () -> AppsBridge.control(frozen));
                }
                AppsBridge.control(frozen, new JSONObject().put("voucher", "real"));
                check(MemoryBridge.last[7].equals(action), "Dispatch exact provider method");
                if (!action.equals("launch")) check(new JSONObject(MemoryBridge.last[9]).getJSONObject("confirmation").getString("voucher").equals("real"), "Voucher out of band");
            }
        }
        WorkspacePolicy.denied = true;
        fails("APP_NOT_ALLOWED", () -> AppsBridge.prepareApproval(args("launch")));
        fails("APP_NOT_ALLOWED", () -> AppsBridge.control(args("launch"))); WorkspacePolicy.denied = false;
        for (String key : new String[]{"confirmation", "approved", "uid", "userId", "appIdentity"})
            fails("INVALID_ARGUMENT", () -> AppsBridge.prepareApproval(change("set_permission", "android").put(key, true)));
        fails("TAKU_ROOT_PROTECTED", () -> AppsBridge.prepareApproval(change("set_permission", "taku").put("scope", "taku.root")));
        fails("INVALID_STATE", () -> AppsBridge.prepareApproval(change("revoke_permission", "android").put("state", "grant")));
        fails("INVALID_PERMISSION", () -> AppsBridge.prepareApproval(change("set_permission", "android").put("permission", "android.permission.CAMERA;id")));
        fails("INVALID_APP_PACKAGE", () -> AppsBridge.control(args("details").put("packageName", "com.a\n")));
        fails("APPS_ACTION_UNSUPPORTED", () -> AppsBridge.control(new JSONObject().put("action", JSONObject.NULL)));
        fails("APPS_ACTION_UNSUPPORTED", () -> AppsBridge.control(args("bogus")));
        JSONObject runtime = AppsBridge.prepareApproval(change("set_permission", "android")).arguments().put("confirmation", new JSONObject().put("voucher", "real"));
        int pm = MemoryBridge.pmCalls;
        MemoryBridge.consume = false;
        fails("APPS_CONFIRMATION_REQUIRED", () -> AppsBridge.runtimePermission(runtime));
        check(MemoryBridge.pmCalls == pm, "No pm without provider consumption"); MemoryBridge.consume = true;
        MemoryBridge.wrongTarget = true;
        fails("APPS_CONFIRMATION_REQUIRED", () -> AppsBridge.runtimePermission(runtime));
        check(MemoryBridge.pmCalls == pm, "Exact authorization echo required"); MemoryBridge.wrongTarget = false;
        MemoryBridge.pmFails = true; fails("PERMISSION_MODIFICATION_UNAVAILABLE", () -> AppsBridge.runtimePermission(runtime)); MemoryBridge.pmFails = false;
        MemoryBridge.granted = true; fails("PERMISSION_UPDATE_NOT_VERIFIED", () -> AppsBridge.runtimePermission(runtime)); MemoryBridge.granted = false;
        JSONObject result = AppsBridge.runtimePermission(runtime);
        check(result.getBoolean("verified") && !result.getBoolean("granted"), "Verified revoke only after readback");
        check(Arrays.equals(MemoryBridge.pmCommand, new String[]{"/system/bin/pm", "revoke", "--user", "10", "com.example.app", "android.permission.CAMERA"}), "No shell interpolation / exact user pkg permission");
        runtime.put("state", "grant"); MemoryBridge.granted = true;
        check(AppsBridge.runtimePermission(runtime).getBoolean("granted"), "Verified grant");
        MemoryBridge.changed = true; fails("APP_CHANGED", () -> AppsBridge.runtimePermission(runtime)); MemoryBridge.changed = false;
        MemoryBridge.error = "APP_NOT_FOUND"; fails("APP_NOT_FOUND", () -> AppsBridge.control(args("details"))); MemoryBridge.error = "";
        MemoryBridge.missing = true; fails("APPS_SOURCE_UNAVAILABLE", () -> AppsBridge.control(args("details"))); MemoryBridge.missing = false;
        System.out.println("AppsBridgeTest: " + checks + " checks passed");
    }
}
final class MemoryBridge {
    static int calls, pmCalls; static String[] last, pmCommand;
    static boolean consume = true, wrongTarget, pmFails, granted, changed, missing;
    static String error = "";
    static String command(String... args) throws Exception {
        calls++; last = args;
        if (args[0].equals("/system/bin/pm")) { pmCalls++; pmCommand = args; if (pmFails) throw new IOException("System denied"); return ""; }
        if (missing) return "";
        JSONObject input = new JSONObject(args[9]), result = new JSONObject();
        if (!error.isEmpty()) return new JSONObject().put("ok", false).put("code", error).toString();
        switch (args[7]) {
            case "resolve_action" -> result.put("packageName", input.getString("packageName")).put("appName", "示例应用")
                    .put("appIdentity", AppsBridgeTest.ID).put("launchActivity", "com.example.app/.Main");
            case "consume_permission_voucher" -> {
                if (!consume) return new JSONObject().put("ok", false).put("code", "APPS_CONFIRMATION_REQUIRED").toString();
                result = new JSONObject(input.toString()).put("authorized", true).put("uid", 1010001).put("userId", 10);
                if (wrongTarget) result.put("permission", "android.permission.RECORD_AUDIO");
            }
            case "permissions" -> result.put("appIdentity", changed ? "b".repeat(64) : AppsBridgeTest.ID).put("runtimePermissions", new JSONObject()
                    .put("permissions", new JSONArray().put(new JSONObject().put("name", "android.permission.CAMERA").put("granted", granted))));
            default -> result.put("method", args[7]);
        }
        return new JSONObject().put("ok", true).put("result", result).toString();
    }
    static JSONObject contentResult(String value) { return value.isEmpty() ? null : new JSONObject(value); }
}
final class PhoneAppCatalog {
    static int queries;
    static int currentUser() { return 10; }
    static JSONObject query(JSONObject input) { queries++; return new JSONObject(input.toString()); }
}
final class WorkspacePolicy {
    static boolean denied;
    static void requireAppAllowed(String pkg) throws IOException { if (denied) throw new IOException("APP_NOT_ALLOWED"); }
}
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) { return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name); }
}
