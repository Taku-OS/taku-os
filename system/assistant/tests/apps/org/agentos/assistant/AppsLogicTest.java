package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AppsLogicTest {
    private static int checks;
    private static final String ID = "a".repeat(64);
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static AppsLogic.App app(String pkg, String name, boolean system, boolean updated, boolean enabled, boolean launcher, long time, int uid) {
        return new AppsLogic.App(pkg, name, null, 12345678901L, system, updated, enabled, false, launcher, time, time + 1, uid);
    }
    private static JSONObject change(String target) {
        return new JSONObject().put("packageName", "com.example.app").put("target", target).put("state", target.equals("taku") ? "deny" : "revoke")
                .put(target.equals("taku") ? "scope" : "permission", target.equals("taku") ? "memory.read" : "android.permission.CAMERA").put("appIdentity", ID);
    }
    private static JSONObject confirmed(String action, JSONObject args) {
        JSONObject card = new JSONObject().put("tool", "taku_phone.apps").put("arguments", new JSONObject(args.toString()).put("action", action));
        String decision = UiConfirmationVouchers.phoneApprovalDecision(card);
        return new JSONObject(args.toString()).put("confirmation", new JSONObject().put("key", "apps-key").put("threadId", "t").put("turnId", "v")
                .put("voucher", UiConfirmationVouchers.issue("apps-key", "t", "v", decision)));
    }
    private static final class Source implements AppsStore.Source {
        final AtomicInteger writes = new AtomicInteger(), resolves = new AtomicInteger();
        boolean changed;
        public List<AppsLogic.App> apps() { return List.of(app("com.example.app", "示例应用", false, false, true, true, 100, 10001)); }
        public JSONObject details(String pkg) { return new JSONObject().put("packageName", pkg); }
        public JSONObject permissions(String pkg) { return details(pkg); }
        public JSONObject resolve(String action, JSONObject input) {
            resolves.incrementAndGet(); return new JSONObject().put("packageName", input.getString("packageName")).put("appIdentity", changed ? "b".repeat(64) : ID);
        }
        public JSONObject launch(JSONObject input) { writes.incrementAndGet(); return new JSONObject().put("launched", true); }
        public JSONObject setTaku(AppsLogic.Change change, String identity) { writes.incrementAndGet(); return new JSONObject().put("state", change.state()); }
        public JSONObject androidPermission(JSONObject input) throws Exception {
            AppsStore.call(this, "consume_permission_voucher", input); writes.incrementAndGet(); return new JSONObject().put("verified", true);
        }
    }
    public static void main(String[] ignored) throws Exception {
        List<AppsLogic.App> apps = List.of(app("com.z", "Alpha", false, false, true, true, 4, 10001),
                app("com.a", "alpha", false, false, false, false, 4, 10002), app("com.cn", "微信测试", false, false, true, true, 8, 10003),
                app("com.sys", "System", true, false, true, true, 3, 10004), app("com.updated", "Updated", true, true, true, false, 6, 10005));
        var defaults = AppsLogic.query(Map.of());
        check(defaults.scope().equals("user") && defaults.limit() == 50 && defaults.includeDisabled() && !defaults.launchableOnly(), "List defaults");
        check(AppsLogic.list(apps, defaults).apps().stream().map(AppsLogic.App::packageName).toList().equals(List.of("com.a", "com.z", "com.cn")), "Name sort and deterministic tie");
        for (String query : List.of("微信", "COM.CN", "测试")) check(AppsLogic.list(apps, AppsLogic.query(Map.of("query", query))).total() == 1, "Unicode/case query");
        check(AppsLogic.list(apps, AppsLogic.query(Map.of("scope", "system"))).total() == 2, "Updated systems are system apps");
        check(AppsLogic.list(apps, AppsLogic.query(Map.of("includeDisabled", false))).total() == 2, "Disabled filter");
        check(AppsLogic.list(apps, AppsLogic.query(Map.of("launchableOnly", true))).total() == 2, "Launcher filter");
        for (String sort : List.of("installedAt", "updatedAt")) {
            var page = AppsLogic.list(apps, AppsLogic.query(Map.of("sort", sort, "limit", 2)));
            check(page.apps().get(0).packageName().equals("com.cn") && page.apps().get(1).packageName().equals("com.a") && page.nextOffset() == 2, "Newest first and paging");
        }
        check(AppsLogic.list(apps, AppsLogic.query(Map.of("offset", 4096, "limit", 100))).apps().isEmpty(), "Beyond end empty");
        check(AppsLogic.list(apps, AppsLogic.query(Map.of("offset", 3))).nextOffset() == null, "End no cursor");
        check(AppsLogic.list(apps, AppsLogic.query(Map.of("sort", "package", "scope", "all"))).apps().get(0).packageName().equals("com.a"), "Package order");
        for (Object value : List.of(-1, 4097, 1.0, "2", JSONObject.NULL)) fails("INVALID_OFFSET", () -> AppsLogic.query(Map.of("offset", value)));
        for (Object value : List.of(0, 101, 1.0, true)) fails("INVALID_LIMIT", () -> AppsLogic.query(Map.of("limit", value)));
        fails("INVALID_ARGUMENT", () -> AppsLogic.query(Map.of("includeDisabled", "true")));
        fails("INVALID_SCOPE", () -> AppsLogic.query(Map.of("scope", "thirdparty")));
        fails("INVALID_SORT", () -> AppsLogic.query(Map.of("sort", "random")));
        fails("INVALID_QUERY", () -> AppsLogic.query(Map.of("query", "x\n")));
        for (Object pkg : List.of("", "foo", "org.app;id", "org.app\n", 1, "x".repeat(201))) fails("INVALID_APP_PACKAGE", () -> AppsLogic.packageName(pkg));
        check(AppsLogic.packageName("android").equals("android"), "Core metadata readable");
        fails("PROTECTED_PACKAGE", () -> AppsLogic.mutable(apps.get(0), true, false));
        fails("PROTECTED_PACKAGE", () -> AppsLogic.mutable(app("com.core", "Core", true, false, true, true, 0, 1001000), false, false));
        fails("PERMISSION_MODIFICATION_DENIED", () -> AppsLogic.mutable(apps.get(0), false, true));
        fails("APP_DISABLED", () -> AppsLogic.launchable(apps.get(1)));
        fails("APP_NOT_LAUNCHABLE", () -> AppsLogic.launchable(apps.get(4)));
        var suspended = new AppsLogic.App("com.a", "a", "1", 1, false, false, true, true, true, 0, 0, 10001);
        fails("APP_SUSPENDED", () -> AppsLogic.launchable(suspended));
        fails("TAKU_ROOT_PROTECTED", () -> AppsLogic.change("set_permission", Map.of("packageName", "com.a", "target", "taku", "scope", "taku.root", "state", "allow")));
        fails("INVALID_STATE", () -> AppsLogic.change("revoke_permission", Map.of("packageName", "com.a", "target", "android", "permission", "android.permission.CAMERA", "state", "grant")));
        fails("PERMISSION_NOT_DECLARED", () -> AppsLogic.declared(null, "android.permission.CAMERA"));
        fails("PERMISSION_NOT_DECLARED", () -> AppsLogic.declared(new String[]{"android.permission.RECORD_AUDIO"}, "android.permission.CAMERA"));
        AppsLogic.declared(new String[]{"android.permission.CAMERA"}, "android.permission.CAMERA");
        fails("PERMISSION_NOT_RUNTIME", () -> AppsLogic.runtime(false, 37));
        fails("PERMISSION_NOT_RUNTIME", () -> AppsLogic.runtime(true, 22));
        AppsLogic.runtime(true, 23);
        Source source = new Source();
        check(AppsStore.call(source, "list", new JSONObject()).getJSONArray("apps").getJSONObject(0).getLong("versionCode") == 12345678901L, "Long version code preserved");
        for (String action : List.of("set_permission", "revoke_permission")) for (String target : List.of("taku", "android")) {
            JSONObject raw = change(target); int writes = source.writes.get(), resolves = source.resolves.get();
            fails("APPS_CONFIRMATION_REQUIRED", () -> AppsStore.call(source, action, raw));
            check(source.writes.get() == writes && source.resolves.get() == resolves, "Raw call fails before lookup or side effects");
            JSONObject approved = confirmed(action, raw);
            JSONObject tampered = new JSONObject(approved.toString()).put(target.equals("taku") ? "scope" : "permission", target.equals("taku") ? "memory.write" : "android.permission.RECORD_AUDIO");
            fails("APPS_CONFIRMATION_REQUIRED", () -> AppsStore.call(source, action, tampered));
            source.changed = true; fails("APP_CHANGED", () -> AppsStore.call(source, action, approved)); source.changed = false;
            AppsStore.call(source, action, approved); check(source.writes.get() == writes + 1, "Approved mutation once");
            fails("APPS_CONFIRMATION_REQUIRED", () -> AppsStore.call(source, action, approved));
            check(source.writes.get() == writes + 1, "Replay has no effects");
        }
        JSONObject concurrent = confirmed("set_permission", change("taku")); int before = source.writes.get();
        CountDownLatch start = new CountDownLatch(1); List<Thread> threads = new ArrayList<>(); AtomicInteger failures = new AtomicInteger();
        for (int i = 0; i < 8; i++) { Thread thread = new Thread(() -> { try { start.await(); AppsStore.call(source, "set_permission", concurrent); }
            catch (IllegalArgumentException expected) { if (!expected.getMessage().equals("APPS_CONFIRMATION_REQUIRED")) failures.incrementAndGet(); }
            catch (Exception unexpected) { failures.incrementAndGet(); } }); threads.add(thread); thread.start(); }
        start.countDown(); for (Thread thread : threads) thread.join();
        check(source.writes.get() == before + 1 && failures.get() == 0, "Atomic single consumer under contention");
        String base = SensitiveActionConfirmation.appsPermissionDecision("set_permission", "com.a", "taku", "memory.read", "deny", ID);
        check(!base.equals(SensitiveActionConfirmation.appsPermissionDecision("revoke_permission", "com.a", "taku", "memory.read", "deny", ID)), "Action bound");
        for (String alias : List.of("apps", "taku_phone.apps", "taku_phone/apps", "taku_phone__apps")) {
            JSONObject args = change("taku").put("action", "set_permission");
            check(UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool", alias).put("arguments", args)).startsWith("apps:set_permission:"), "UI tool alias");
        }
        fails("INVALID_ARGUMENT", () -> AppsStore.call(source, "list", new JSONObject().put("confirmation", new JSONObject())));
        fails("APPS_ACTION_UNSUPPORTED", () -> AppsStore.call(source, "install", new JSONObject()));
        System.out.println("AppsLogicTest: " + checks + " checks passed");
    }
}
