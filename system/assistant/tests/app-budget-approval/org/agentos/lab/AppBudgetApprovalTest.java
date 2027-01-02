package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import org.json.JSONObject;

/** Real native tool, gate, and rule storage. Host adapters stand in for Android and the broker session. */
public final class AppBudgetApprovalTest {
    static final String PKG = "com.instagram.android";
    static int checks, calls;
    static AppBudgetStore store;

    static void check(boolean ok, String detail) {
        checks++;
        if (!ok) throw new AssertionError(detail);
    }

    interface Action { void run() throws Exception; }

    static void rejects(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException | SecurityException | IllegalStateException | IllegalArgumentException error) {
            check(code.equals(error.getMessage()), "Expected " + code + ", got " + error);
        }
    }

    static JSONObject request(String action) {
        // Argument flags are untrusted even when a caller claims full permission.
        var args = new JSONObject().put("action", action).put("packageName", PKG)
                .put("permissionMode", "full").put("confirmed", true);
        if ("set_budget".equals(action)) args.put("dailyLimitMinutes", 30);
        return new JSONObject().put("threadId", "test").put("_budgetUser", 10).put("arguments", args);
    }

    static JSONObject run(JSONObject call, boolean approved) throws Exception {
        return PhoneContentWellbeing.execute(call, approved, (args, user) -> {
            calls++;
            check(user == 10, "wrong Android user");
            check(args.getString("permissionMode").equals(NativeBridge.mode)
                    && args.getBoolean("confirmed") == approved, "untrusted approval flags");
            if (ContentWellbeingPolicy.observation(args)) return store.get(PKG);
            return store.change(args, args.getString("permissionMode"), args.getBoolean("confirmed"), 1000);
        });
    }

    public static void main(String[] args) throws Exception {
        store = new AppBudgetStore(new File(args[0]));
        var set = request("set_budget");
        var read = request("evaluate");
        var clear = request("clear_budget");
        String rev = run(set, true).getString("revision");
        check(run(read, false).getString("revision").equals(rev), "initial rule");
        WorkspacePolicy.blocked = true;
        rejects("APP_NOT_ALLOWED", () -> run(read, false));
        rejects("APP_NOT_ALLOWED", () -> run(set, true));
        rejects("APP_NOT_ALLOWED", () -> run(request("clear_budget "), true));
        rejects("CONTENT_BUDGET_CONFIRMATION_REQUIRED", () -> run(clear, false));
        NativeBridge.mode = "full";
        rejects("CONTENT_BUDGET_CONFIRMATION_REQUIRED", () -> run(clear, false));
        NativeBridge.mode = "readOnly";
        rejects("CONTENT_BUDGET_READ_ONLY", () -> run(clear, true));
        NativeBridge.mode = "ask";
        var unbound = request("clear_budget");
        unbound.remove("_budgetUser");
        unbound.getJSONObject("arguments").put("_budgetUser", 10);
        rejects("ANDROID_USER_CHANGED", () -> run(unbound, true));
        PhoneAppCatalog.user = 0;
        rejects("ANDROID_USER_CHANGED", () -> run(clear, true));
        PhoneAppCatalog.user = 10;
        check(calls == 2, "blocked requests reached the provider");
        clear.getJSONObject("arguments").put("expectedRevision", "stale");
        rejects("BUDGET_REVISION_CHANGED", () -> run(clear, true));
        check(store.get(PKG).getString("revision").equals(rev), "stale cancellation removed the rule");
        clear.getJSONObject("arguments").put("expectedRevision", rev);
        var removed = run(clear, true);
        check(removed.getBoolean("cleared") && removed.length() == 2 && PKG.equals(removed.getString("packageName")),
                "cancellation should only acknowledge removal");
        rejects("APP_NOT_ALLOWED", () -> run(read, false));
        WorkspacePolicy.blocked = false;
        rejects("BUDGET_NOT_FOUND", () -> run(read, false));
        rejects("ANDROID_USER_CHANGED", () -> PhoneContentWellbeing.execute(read, false, (input, user) -> {
            PhoneAppCatalog.user = 0;
            return new JSONObject();
        }));
        PhoneAppCatalog.user = 10;
        rejects("APP_NOT_ALLOWED", () -> PhoneContentWellbeing.execute(read, false, (input, user) -> {
            WorkspacePolicy.blocked = true;
            return new JSONObject();
        }));
        System.out.println("AppBudgetApprovalTest: " + checks + " checks passed (host adapters)");
    }
}

final class NativeBridge {
    static String mode = "ask";
    static String callPermission(JSONObject call) { return mode; }
}
final class PhoneAppCatalog {
    static int user = 10;
    static int currentUser() { return user; }
}
final class WorkspacePolicy {
    static boolean blocked;
    static void requireAppAllowed(String pkg) throws IOException {
        if (blocked) throw new IOException("APP_NOT_ALLOWED");
    }
}
