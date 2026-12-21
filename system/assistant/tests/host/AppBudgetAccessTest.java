package org.agentos.assistant;

import java.nio.file.Files;
import java.time.ZoneOffset;
import org.agentos.lab.AppBudgetStore;
import org.agentos.lab.ContentWellbeingPolicy;
import org.agentos.lab.WorkspaceAccess;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real policy parser, persisted ledger and clock. Only elapsed time and foreground are supplied. */
public final class AppBudgetAccessTest {
    private static final String IG = "com.instagram.android", OTHER = "com.android.settings";
    private static final long NOW = 1_797_579_000_000L;
    private static int checks;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    private static AppBudgetClock tick(AppBudgetStore store, AppBudgetAccess access,
            long offset, String foreground) throws Exception {
        var snapshot = store.snapshot();
        access.reconcile(snapshot.clock());
        var clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), NOW + offset, ZoneOffset.UTC);
        clock.advance(NOW + offset, offset, 1, access.allows(foreground) ? foreground : null);
        store.checkpoint(snapshot);
        return clock;
    }

    private static void rejects(JSONObject request, String field) throws Exception {
        try {
            ContentWellbeingPolicy.budget(request);
            throw new AssertionError("expected rejection of " + field);
        } catch (IllegalArgumentException expected) {
            check(("CONTENT_FIELD_INVALID:" + field).equals(expected.getMessage()), "invalid " + field);
        }
    }

    private static void legacyWarning() throws Exception {
        JSONObject request = new JSONObject().put("action", "set_budget").put("packageName", IG)
                .put("dailyLimitMinutes", 1).put("permissionMode", "readOnly").put("confirmed", false);
        for (Object warning : new Object[]{0, 100, 101, JSONObject.NULL}) {
            request.put("warnAtPercent", warning);
            rejects(request, "warnAtPercent"); // Open access remains strict.
            ContentBudgetManager.normalizeLegacyWarning(request);
            var budget = ContentWellbeingPolicy.budget(request);
            check(budget.getInt("warnAtPercent") == 80 && budget.getInt("dailyLimitMinutes") == 1,
                    "legacy warning fallback preserves the deadline");
            check(!request.getBoolean("confirmed") && "readOnly".equals(request.getString("permissionMode")),
                    "legacy authorization untouched");
        }
        for (Object warning : new Object[]{"100", 100.5}) {
            request.put("warnAtPercent", warning);
            ContentBudgetManager.normalizeLegacyWarning(request);
            rejects(request, "warnAtPercent");
        }
        request.put("warnAtPercent", 95);
        ContentBudgetManager.normalizeLegacyWarning(request);
        check(ContentWellbeingPolicy.budget(request).getInt("warnAtPercent") == 95, "valid warning preserved");
        request.put("dailyLimitMinutes", 0).put("warnAtPercent", 100);
        ContentBudgetManager.normalizeLegacyWarning(request);
        rejects(request, "dailyLimitMinutes");
        request.put("action", "clear_budget").put("warnAtPercent", 100);
        ContentBudgetManager.normalizeLegacyWarning(request);
        check(request.getInt("warnAtPercent") == 100, "only legacy set_budget");
    }

    public static void main(String[] args) throws Exception {
        legacyWarning();
        var poll = new JSONObject().put("action", "poll");
        var result = ContentBudgetManager.legacyPoll(poll);
        check(result.length() == 2 && result.getJSONArray("evaluations").length() == 0
                && result.getJSONArray("errors").length() == 0, "empty legacy poll response");
        check(ContentBudgetManager.legacyPoll(poll.put("packageName", IG)) == null, "no per-app poll");
        check(ContentBudgetManager.legacyPoll(new JSONObject().put("action", "evaluate")) == null,
                "no empty evaluation for missing package");

        check(ContentBudgetManager.nextWakeup(60_000, 0, true, false) == 15_000, "bounded checkpoint");
        check(ContentBudgetManager.nextWakeup(60_000, 14_999, true, false) == 1, "task callbacks cannot defer a checkpoint");
        check(ContentBudgetManager.nextWakeup(900, 0, true, true) == 900, "deadline wins even while rechecking policy");
        check(ContentBudgetManager.nextWakeup(Long.MAX_VALUE, 0, false, false) == Long.MAX_VALUE,
                "idle without polling after the reminder disappears");
        check(ContentBudgetManager.nextWakeup(Long.MAX_VALUE, 0, false, true) == 15_000,
                "an idle secondary user with a visible reminder rechecks policy without a task or screen event");
        var dir = Files.createTempDirectory("budget-access");
        var policy = dir.resolve(WorkspaceAccess.FILE_NAME);
        try {
            var store = new AppBudgetStore(dir.toFile());
            for (String pkg : new String[]{IG, OTHER}) {
                store.change(new JSONObject().put("action", "set_budget").put("packageName", pkg)
                        .put("dailyLimitMinutes", 1), "ask", true, NOW);
            }
            JSONObject raw = WorkspaceAccess.read(policy.toFile());
            var initial = AppBudgetAccess.parse(raw);
            check(initial.allows(IG) && !initial.allows("org.taku.vault"), "defaults");
            tick(store, initial, 0, IG);
            tick(store, initial, 22_224, IG);
            var resumed = tick(new AppBudgetStore(dir.toFile()), initial, 24_257, IG);
            check(resumed.used(IG) == 24_257 && resumed.delay(NOW + 24_257) == 35_743,
                    "persisted progress and deadline after restart");
            Files.writeString(policy, raw.put("blockedPackages", new JSONArray().put(IG)).put("revision", 1).toString());
            var denied = AppBudgetAccess.parse(WorkspaceAccess.read(policy.toFile()));
            check(!denied.allows(IG) && denied.allows(OTHER), "per-package revocation");
            try {
                denied.require(IG);
                throw new AssertionError("read should be denied");
            } catch (SecurityException expected) { check("APP_NOT_ALLOWED".equals(expected.getMessage()), "denial"); }
            tick(store, denied, 25_000, IG);
            check(store.snapshot().clock().optString("active").isEmpty(), "discard open interval");
            var blocked = tick(store, denied, 100_000, IG);
            check(!blocked.due(IG) && blocked.used(IG) == 24_257, "blocked beyond deadline");
            tick(store, denied, 101_000, OTHER);
            check(tick(store, denied, 107_231, OTHER).used(OTHER) == 6231, "other app still counts");
            var allowed = AppBudgetAccess.parse(raw.put("blockedPackages", new JSONArray()).put("revision", 2));
            check(tick(store, allowed, 110_000, IG).used(IG) == 24_257, "no retroactive credit");
            check(tick(store, allowed, 111_000, IG).used(IG) == 25_257, "resume only new use");
            var missed = AppBudgetAccess.parse(raw.put("revision", 4));
            check(tick(store, missed, 180_000, IG).used(IG) == 25_257, "missed block then unblock during outage");
            var unavailable = AppBudgetAccess.UNAVAILABLE;
            check(!unavailable.allows(IG), "policy errors must deny");
            tick(store, unavailable, 200_000, IG);
            check(tick(store, missed, 220_000, IG).used(IG) == 25_257, "ignore unverifiable interval");
            check(tick(store, missed, 254_743, IG).due(IG), "ordinary reminder still due after remaining time");
        } finally {
            Files.deleteIfExists(policy);
            Files.deleteIfExists(dir.resolve("app-budgets.json"));
            Files.deleteIfExists(dir);
        }
        System.out.println("AppBudgetAccessTest: " + checks + " checks passed");
    }
}
