package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** `taku.agent.invoke` in the App Permission Center: default deny, manual-only, YOLO open, legacy grants. */
public final class AgentInvokeScopeTest {
    private static final String SCOPE = AppPermissionPolicy.SCOPE_TAKU_AGENT_INVOKE;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static JSONObject app(String pkg, String cert, boolean internet) throws Exception {
        return new JSONObject().put("uid", 10300).put("packageName", pkg).put("label", pkg).put("versionName", "1")
                .put("versionCode", 1L).put("enabled", true).put("certSha256", cert).put("apkFingerprint", cert + ":1:1")
                .put("hasInternet", internet).put("hasHighRiskPermissions", false).put("installerPackage", "com.android.shell");
    }

    private static boolean allowed(AppPermissionPolicy.Store store, JSONObject app) {
        try {
            return store.check(app, SCOPE).getBoolean("allowed");
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static JSONObject entry(JSONObject snapshot, String pkg) throws Exception {
        JSONArray apps = snapshot.getJSONArray("apps");
        for (int i = 0; i < apps.length(); i++) {
            if (pkg.equals(apps.getJSONObject(i).getString("packageName"))) return apps.getJSONObject(i);
        }
        throw new AssertionError("missing " + pkg);
    }

    public static void main(String[] args) throws Exception {
        check("taku.agent.invoke".equals(SCOPE), "scope literal is the documented contract");
        check(AppPermissionPolicy.SCOPES.contains(SCOPE), "listed with the other scopes");
        check(AppPermissionPolicy.MANUAL_ONLY_SCOPES.contains(SCOPE), "auto mode never grants it by itself");

        File dir = Files.createTempDirectory("agent-invoke-scope-test").toFile();
        File file = new File(dir, "app-permissions.json");
        JSONObject chat = app("com.example.chat", "cc33", false);
        JSONArray catalog = new JSONArray().put(chat);
        AppPermissionPolicy.Store store = new AppPermissionPolicy.Store(file,
                (a, scope) -> new AppPermissionPolicy.AutoVerdict(true, true, "Test auto evaluator"));

        // Default deny.
        check(!allowed(store, chat), "default deny mode refuses taku.agent.invoke");
        check(!entry(store.snapshot(catalog, ""), "com.example.chat").getJSONObject("effectiveScopes").getBoolean(SCOPE),
                "snapshot lists the scope as false");

        // Manual: the GUI grants it; the CLI cannot in manual mode; taku.control does not imply it.
        store.setMode("manual", null, "ui", catalog);
        store.setScope("com.example.chat", "taku.control", true, "ui", catalog);
        check(!allowed(store, chat), "taku.control does not imply taku.agent.invoke");
        try {
            store.setScope("com.example.chat", SCOPE, true, "cli", catalog);
            throw new AssertionError("CLI must not grant in manual mode");
        } catch (IOException expected) {
            check("MANUAL_MODE_LOCKED".equals(expected.getMessage()), "MANUAL_MODE_LOCKED");
        }
        JSONObject granted = store.setScope("com.example.chat", SCOPE, true, "ui", catalog);
        check(entry(granted, "com.example.chat").getJSONObject("scopes").getBoolean(SCOPE), "explicit grant stored");
        check(allowed(store, chat), "manual UI grant allows taku.agent.invoke");
        check(!allowed(store, app("com.example.chat", "evil", false)), "a re-signed package loses the grant");

        // Auto: never granted by the evaluator, an explicit grant still counts.
        store.reset("com.example.chat", "ui", catalog);
        store.setMode("auto", null, "ui", catalog);
        JSONObject verdict = store.check(chat, SCOPE);
        check(!verdict.getBoolean("allowed") && "auto:manual_only".equals(verdict.getString("by")),
                "auto mode leaves taku.agent.invoke to the user");
        check(store.check(chat, "taku.control").getBoolean("allowed"), "evaluator still grants taku.control");
        check(!allowed(store, chat), "an auto grant never includes taku.agent.invoke");

        // YOLO opens it; an explicit manual denial still wins.
        store.setMode("yolo", false, "ui", catalog);
        store.reset("com.example.chat", "ui", catalog);
        check(allowed(store, chat), "yolo opens taku.agent.invoke");
        store.setScope("com.example.chat", SCOPE, false, "ui", catalog);
        check(!allowed(store, chat), "explicit denial overrides yolo");
        check(store.check(chat, "memory.read").getBoolean("allowed"), "other yolo scopes stay materialized");

        // CLI (Agent/ADB) may grant in auto and YOLO mode, like the other non-root scopes, but never
        // in Block mode, whose only per-app exception is the user's own grant of this scope.
        store.setMode("auto", null, "ui", catalog);
        store.setScope("com.example.chat", SCOPE, true, "cli", catalog);
        check(allowed(store, chat), "an Agent grants it in auto mode");
        store.setMode("deny", null, "ui", catalog);
        store.setScope("com.example.chat", SCOPE, false, "cli", catalog);
        check(!allowed(store, chat), "an Agent may revoke it in Block mode");
        try {
            store.setScope("com.example.chat", SCOPE, true, "cli", catalog);
            throw new AssertionError("CLI must not grant the Block-mode exception");
        } catch (IOException expected) {
            check("DENY_MODE_LOCKED".equals(expected.getMessage()), "DENY_MODE_LOCKED");
        }
        check(!allowed(store, chat), "the refused write changed nothing");
        store.setScope("com.example.chat", "memory.read", true, "cli", catalog);
        check(!store.check(chat, "memory.read").getBoolean("allowed"), "other scopes saved in Block mode stay inactive");

        // The lock-screen card's Allow (AgentActionProvider.consent) in Block mode, the default: the
        // requesting app's taku.agent.invoke alone, written as the App permissions switch writes it.
        // The mode stays deny and other apps' stored grants stay ineffective.
        File consentFile = new File(dir, "consent.json");
        AppPermissionPolicy.Store fresh = new AppPermissionPolicy.Store(consentFile,
                (a, scope) -> new AppPermissionPolicy.AutoVerdict(false, false, "unused"));
        JSONObject shop = app("com.example.shop", "dd44", true);
        JSONArray both = new JSONArray().put(chat).put(shop);
        // Earlier the user allowed the shop several things in manual mode, then chose Block.
        fresh.setMode("manual", null, "ui", both);
        for (String scope : new String[]{"memory.read", "memory.write", "taku.control"}) {
            fresh.setScope("com.example.shop", scope, true, "ui", both);
        }
        fresh.setMode("deny", null, "ui", both);
        check(!fresh.check(shop, "memory.read").getBoolean("allowed"), "Block mode pauses the shop's grants");
        JSONObject before = fresh.check(chat, SCOPE);
        check(!before.getBoolean("allowed") && "deny".equals(before.getString("mode")) && "mode:deny".equals(before.getString("by")),
                "the verdict tells the card the mode (deny: not a user decision, the card may ask)");
        org.agentos.assistant.AgentActionPolicy.checkScopeGrant(before.getString("mode"), "ui");
        fresh.setScope("com.example.chat", SCOPE, true, "ui", both);
        JSONObject after = fresh.check(chat, SCOPE);
        check(after.getBoolean("allowed") && "manual:grant".equals(after.getString("by")), "Allow grants exactly the scope");
        JSONObject state = fresh.snapshot(both, "");
        check("deny".equals(state.getString("mode")), "the mode stays deny");
        JSONObject consented = entry(state, "com.example.chat").getJSONObject("effectiveScopes");
        check(consented.getBoolean(SCOPE) && !consented.getBoolean("memory.read") && !consented.getBoolean("taku.control")
                && !consented.getBoolean("memory.write") && !consented.getBoolean("taku.root"), "and nothing else; the GUI shows it");
        JSONObject other = entry(state, "com.example.shop").getJSONObject("effectiveScopes");
        check(!other.getBoolean("memory.read") && !other.getBoolean("memory.write") && !other.getBoolean("taku.control"),
                "another app's stored grants stay ineffective");
        for (String scope : new String[]{"memory.read", "memory.write", "taku.control"}) {
            check(!fresh.check(shop, scope).getBoolean("allowed"), "Block still refuses the shop's " + scope);
        }
        check(!allowed(fresh, shop), "and the other app has no AI actions");
        try {
            org.agentos.assistant.AgentActionPolicy.checkScopeGrant("deny", "cli");
            throw new AssertionError("an Agent's Allow must not grant in Block mode");
        } catch (org.agentos.assistant.AgentActionPolicy.Failure expected) {
            check("USER_ONLY".equals(expected.code), "USER_ONLY");
        }
        try {
            fresh.setScope("com.example.shop", SCOPE, true, "cli", both);
            throw new AssertionError("the store refuses an Agent's Block-mode exception too");
        } catch (IOException expected) {
            check("DENY_MODE_LOCKED".equals(expected.getMessage()), "DENY_MODE_LOCKED for the store");
        }
        // A grant of this scope the user made before choosing Block is the same exception: shown and revocable.
        fresh.setMode("manual", null, "ui", both);
        fresh.setScope("com.example.shop", SCOPE, true, "ui", both);
        fresh.setMode("deny", null, "ui", both);
        check(allowed(fresh, shop) && !fresh.check(shop, "taku.control").getBoolean("allowed"),
                "an earlier AI-actions grant stays the shop's only exception in Block mode");
        fresh.setScope("com.example.shop", SCOPE, false, "ui", both);
        check(!allowed(fresh, shop), "and the user can revoke it there");
        fresh.setScope("com.example.chat", SCOPE, false, "ui", both);
        check("manual:deny".equals(fresh.check(chat, SCOPE).getString("by")),
                "a switch the user turned off reads manual:deny (the lock-screen menu hides that app)");
        check("deny".equals(fresh.snapshot(both, "").getString("mode")), "revoking leaves the mode alone too");

        // Undecided versus denied: switching other scopes is no decision about AI actions.
        File decideFile = new File(dir, "decide.json");
        AppPermissionPolicy.Store decide = new AppPermissionPolicy.Store(decideFile,
                (a, scope) -> new AppPermissionPolicy.AutoVerdict(false, false, "unused"));
        decide.setMode("manual", null, "ui", both);
        decide.setScope("com.example.chat", "memory.read", true, "ui", both);
        JSONObject unset = decide.check(chat, SCOPE);
        check(!unset.getBoolean("allowed") && "manual:unset".equals(unset.getString("by")),
                "a grant made for another scope leaves AI actions undecided");
        check(!entry(decide.snapshot(both, ""), "com.example.chat").getJSONObject("scopes").getBoolean(SCOPE),
                "the snapshot still lists every scope as a boolean (the GUI contract)");
        decide.setMode("deny", null, "ui", both);
        check("manual:unset".equals(decide.check(chat, SCOPE).getString("by")), "undecided in Block mode too");
        decide.setMode("yolo", false, "ui", both);
        check("manual:unset".equals(decide.check(chat, SCOPE).getString("by")) && !allowed(decide, chat),
                "YOLO does not open it over a manual grant; still undecided");
        decide.setMode("manual", null, "ui", both);
        decide.setScope("com.example.chat", SCOPE, false, "ui", both);
        check("manual:deny".equals(decide.check(chat, SCOPE).getString("by")), "an explicit off is the user's denial");
        decide.setScope("com.example.chat", "taku.control", true, "ui", both);
        check("manual:deny".equals(decide.check(chat, SCOPE).getString("by")), "and switching another scope keeps it");
        decide.setMode("yolo", false, "ui", both);
        decide.setScope("com.example.shop", "memory.write", false, "ui", both);
        check(allowed(decide, shop), "materializing YOLO keeps AI actions that were on");

        // Grants saved before the scope existed stay valid and read it as false.
        File legacyFile = new File(dir, "legacy.json");
        JSONObject legacyScopes = new JSONObject().put("memory.read", true).put("memory.write", false)
                .put("taku.control", true).put("taku.root", false);
        Files.writeString(legacyFile.toPath(), new JSONObject().put("schemaVersion", 1).put("revision", 4L)
                .put("mode", "manual").put("allowRootInYolo", false).put("recentEvents", new JSONArray())
                .put("grants", new JSONObject().put("com.example.chat", new JSONObject().put("source", "manual")
                        .put("certSha256", "cc33").put("apkFingerprint", "cc33:1:1").put("scopes", legacyScopes)))
                .toString());
        AppPermissionPolicy.Store legacy = new AppPermissionPolicy.Store(legacyFile,
                (a, scope) -> new AppPermissionPolicy.AutoVerdict(false, false, "unused"));
        check(legacy.check(chat, "taku.control").getBoolean("allowed"), "legacy grant keeps working");
        JSONObject undecided = legacy.check(chat, SCOPE);
        check(!undecided.getBoolean("allowed"), "legacy grant reads taku.agent.invoke as not allowed");
        check("manual:unset".equals(undecided.getString("by")),
                "but undecided, not the user's denial (the lock screen offers the app and asks)");
        check(!new JSONObject(Files.readString(legacyFile.toPath())).getJSONObject("grants")
                .getJSONObject("com.example.chat").getJSONObject("scopes").has(SCOPE), "a check never back-fills a decision");
        JSONObject legacyEntry = entry(legacy.snapshot(catalog, ""), "com.example.chat");
        check(!legacyEntry.getJSONObject("scopes").getBoolean(SCOPE), "snapshot fills the missing scope");
        legacy.setScope("com.example.chat", SCOPE, true, "ui", catalog);
        check(legacy.check(chat, SCOPE).getBoolean("allowed"), "legacy grant can be extended");
        check(legacy.check(chat, "memory.read").getBoolean("allowed"), "extending keeps the old scopes");

        // A malformed value is still rejected (fail closed).
        Files.writeString(legacyFile.toPath(), Files.readString(legacyFile.toPath())
                .replace("\"taku.agent.invoke\":true", "\"taku.agent.invoke\":\"yes\""));
        check(!legacy.check(chat, "taku.control").getBoolean("allowed"), "malformed scope value fails closed");

        System.out.println("AgentInvokeScopeTest passed");
    }
}
