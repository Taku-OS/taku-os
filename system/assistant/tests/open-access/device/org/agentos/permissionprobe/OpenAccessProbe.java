package org.agentos.permissionprobe;

import android.app.Instrumentation;
import android.net.Uri;
import android.os.Bundle;
import org.json.JSONObject;

/** Runs as its own ordinary app UID on an isolated emulator; never submits a real mutation. */
public final class OpenAccessProbe extends Instrumentation {
    private String mode;
    private int probeUid;
    private int subjectUid;
    @Override public void onCreate(Bundle arguments) {
        mode = arguments.getString("mode", "control");
        probeUid = Integer.parseInt(arguments.getString("probeUid", "-1"));
        subjectUid = Integer.parseInt(arguments.getString("subjectUid", "-1"));
        start();
    }
    private JSONObject call(String authority, String method, String arg) throws Exception {
        Bundle reply = getTargetContext().getContentResolver().call(Uri.parse("content://" + authority), method, arg, null);
        return new JSONObject(reply.getString("result"));
    }
    @Override public void onStart() {
        Bundle output = new Bundle();
        try {
            String open = "org.agentos.assistant.open-access";
            if (mode.equals("workspace-setup")) {
                String gateway = "org.agentos.assistant.agent-gateway";
                JSONObject configured = call(gateway, "setAppPermissionMode", "{\"mode\":\"manual\"}");
                if (!configured.optBoolean("ok")) throw new AssertionError("Fixture mode failed: " + configured);
                for (String scope : new String[]{"taku.control", "taku.root"}) {
                    JSONObject granted = call(gateway, "setAppPermissionScope", new JSONObject()
                            .put("packageName", "org.agentos.permissionprobe.control")
                            .put("scope", scope).put("allowed", true).toString());
                    if (!granted.optBoolean("ok")) throw new AssertionError("Fixture grant failed: " + granted);
                }
                // Instrumentation runs with the target app's package visibility. The runner reads
                // the probe UID with adb shell pm list packages -U and passes it explicitly.
                int uid = probeUid;
                if (uid < 10000) throw new AssertionError("Pass the installed third-party probeUid");
                JSONObject verdict = call("org.agentos.assistant.permissions", "check",
                        new JSONObject().put("uid", uid).put("scope", "taku.root").toString());
                if (!verdict.optBoolean("allowed")) throw new AssertionError("Root grant is not effective: " + verdict);
                output.putString("result", new JSONObject().put("passed", true).put("uid", uid)
                        .put("rootGrant", verdict).toString());
                finish(-1, output);
                return;
            }
            if (mode.equals("workspace") || mode.equals("workspace-trusted")) {
                boolean trusted = mode.equals("workspace-trusted");
                int checks = 0;
                for (String method : new String[]{"workspaces/list", "workspaces/inspectUi",
                        "workspaces/frame", "workspaces/configure", "workspaces/release"}) {
                    // No valid lease or mutation input is sent, even if the access guard regresses.
                    JSONObject result = call(open, method, "{");
                    boolean denied = "WORKSPACE_PERMISSION_DENIED".equals(result.optString("code"));
                    if (denied == trusted) throw new AssertionError("Workspace boundary: " + method + " " + result);
                    if (trusted && "PERMISSION_DENIED".equals(result.optString("code")))
                        throw new AssertionError("Trusted caller rejected: " + method + " " + result);
                    checks++;
                }
                JSONObject read = call(open, "reactions/options", "{}");
                if (!read.optBoolean("ok")) throw new AssertionError("Ordinary control read failed: " + read);
                if (trusted) {
                    JSONObject workspaces = call(open, "workspaces/list", "{}");
                    if (!workspaces.optBoolean("ok")) throw new AssertionError("Trusted list failed: " + workspaces);
                    checks++;
                }
                output.putString("result", new JSONObject().put("passed", true).put("mode", mode)
                        .put("uid", android.os.Process.myUid()).put("checks", checks + 1).toString());
                finish(-1, output);
                return;
            }
            if (mode.equals("cards-setup")) {
                JSONObject configured = call("org.agentos.assistant.agent-gateway", "setAppPermissionMode",
                        new JSONObject().put("mode", "manual").toString());
                if (!configured.optBoolean("ok")) throw new AssertionError("Fixture policy failed: " + configured);
                int uid = subjectUid;
                if (uid < 10000) throw new AssertionError("Supply the installed control probe's ordinary subjectUid");
                for (String scope : new String[]{"taku.control", "taku.root"}) {
                    JSONObject set = call("org.agentos.assistant.agent-gateway", "setAppPermissionScope",
                            new JSONObject().put("packageName", "org.agentos.permissionprobe.control")
                                    .put("scope", scope).put("allowed", true).toString());
                    if (!set.optBoolean("ok")) throw new AssertionError("Cannot grant test scope: " + set);
                    JSONObject grant = call("org.agentos.assistant.permissions", "check",
                            new JSONObject().put("uid", uid).put("scope", scope).toString());
                    if (!grant.optBoolean("allowed")) throw new AssertionError("Missing test grant: " + grant);
                }
                output.putString("result", new JSONObject().put("passed", true).put("mode", "manual")
                        .put("explicitRootGrant", true).put("untrustedUid", uid).put("bothGrantsVerified", true).toString());
                finish(-1, output); return;
            }
            if (mode.equals("shortcuts") || mode.equals("trusted-shortcuts")) {
                boolean trusted = mode.equals("trusted-shortcuts");
                int checks = 0;
                for (String method : new String[]{
                        "shortcuts/list", "shortcuts/get", "shortcuts/save", "shortcuts/delete", "shortcuts/run",
                        "shortcuts/test", "shortcuts/runs", "shortcuts/runStatus", "shortcuts/runPreview",
                        "shortcuts/cancel", "shortcuts/export", "shortcuts/import", "shortcuts/templates",
                        "shortcuts/compileGoal", "shortcuts/applyHeal", "shortcuts/triggers/list",
                        "shortcuts/triggers/save", "shortcuts/triggers/delete", "shortcuts/triggers/toggle",
                        "shortcuts/triggers/evaluate", "shortcuts/kv/list", "shortcuts/kv/get", "shortcuts/kv/set",
                        "shortcuts/kv/delete", "shortcuts/clipboardGet", "shortcuts/clipboardSet",
                        "shortcuts/delegate", "shortcuts/openThread", "shortcuts/future-operation",
                        "recordings/start", "recordings/preview", "recordings/inspect", "recordings/step",
                        "recordings/explore", "recordings/pause", "recordings/status", "recordings/drafts",
                        "recordings/createDraft", "recordings/get", "recordings/update", "recordings/end",
                        "recordings/discard", "recordings/future-operation"}) {
                    // Malformed JSON makes this safe even when authorization regresses.
                    JSONObject result = call(open, method, "{");
                    if ("PERMISSION_DENIED".equals(result.optString("code")) == trusted)
                        throw new AssertionError("Wrong shortcut boundary: " + method + " " + result);
                    checks++;
                }
                if (!trusted) {
                    if (!call(open, "reactions/options", "{}").optBoolean("ok"))
                        throw new AssertionError("Ordinary control read failed");
                    checks++;
                    try {
                        getTargetContext().startActivity(new android.content.Intent("org.taku.actionrecorder.ACTION_PREVIEW")
                                .setComponent(new android.content.ComponentName("org.taku.actionrecorder", "org.taku.actionrecorder.ReviewEntry"))
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                        throw new AssertionError("Unsigned app entered the recorder review alias");
                    } catch (SecurityException expected) { checks++; }
                }
                output.putString("result", new JSONObject().put("passed", true).put("checks", checks)
                        .put("uid", android.os.Process.myUid()).put("trusted", trusted).toString());
                finish(-1, output); return;
            }
            if (mode.equals("cards") || mode.equals("trusted-cards")) {
                boolean trusted = mode.equals("trusted-cards");
                int checks = 0;
                if (!trusted) {
                    // The permission-check host is itself trusted-only. Setup verifies both
                    // grants there; an ordinary read proves this caller is not simply blocked globally.
                    if (!call(open, "reactions/options", "{}").optBoolean("ok"))
                        throw new AssertionError("Ordinary control read failed");
                    checks++;
                }
                for (String method : new String[]{"panels/list", "panels/get", "panels/navigation", "panels/open",
                        "panels/pin", "panels/unpin", "panels/rename", "panels/move", "panels/continue",
                        "card-view/read", "card-view/apply", "matter/read", "matter/dispatch", "reply/read", "reply/memory"}) {
                    JSONObject result = call(open, method, method.equals("panels/list") || method.equals("panels/navigation") ? "{}" : "{");
                    if ("PERMISSION_DENIED".equals(result.optString("code")) == trusted)
                        throw new AssertionError("Wrong card boundary: " + method + " " + result);
                    checks++;
                }
                // Omit the thread and tool arguments so a regression cannot make a remote call.
                JSONObject mcp = call(open, "manageAssistant", new JSONObject().put("operation", "mcpServer/tool/call")
                        .put("server", "higgsfield").toString());
                String expectedMcp = trusted ? "INVALID_THREAD_ID" : "PERMISSION_DENIED";
                if (!expectedMcp.equals(mcp.optString("code")))
                    throw new AssertionError("Wrong shared MCP boundary: " + mcp);
                checks++;
                String feed = "org.agentos.agent.home-feed";
                for (String method : new String[]{"feed/list", "feed/get", "feed/publish", "feed/retract", "feed/remove",
                        "feed/restore", "feed/pin", "feed/unpin", "feed/reorder-pins", "feed/generate", "feed/action", "feed/reset", "feed/ask-taku"}) {
                    JSONObject result = call(feed, method, method.equals("feed/list") ? "{}" : "{");
                    if ("PERMISSION_DENIED".equals(result.optString("code")) == trusted)
                        throw new AssertionError("Wrong feed boundary: " + method + " " + result);
                    checks++;
                }
                JSONObject navigation = call("org.agentos.agent.panel-navigation", "navigation", "{}");
                if ("PERMISSION_DENIED".equals(navigation.optString("code")) == trusted)
                    throw new AssertionError("Wrong navigation boundary: " + navigation);
                checks++;
                try {
                    getTargetContext().getContentResolver().openFileDescriptor(Uri.parse("content://" + feed + "/events?invalid=1"), "r").close();
                    throw new AssertionError("Malformed event request unexpectedly opened");
                } catch (java.io.FileNotFoundException expected) {
                    if (String.valueOf(expected.getMessage()).contains("PERMISSION_DENIED") == trusted)
                        throw new AssertionError("Wrong event-stream boundary: " + expected);
                    checks++;
                }
                output.putString("result", new JSONObject().put("passed", true).put("checks", checks)
                        .put("uid", android.os.Process.myUid()).put("trusted", trusted).toString());
                finish(-1, output); return;
            }
            if (mode.equals("setup")) {
                JSONObject configured = call("org.agentos.assistant.agent-gateway", "setAppPermissionMode",
                        new JSONObject().put("mode", "yolo").put("allowRootInYolo", false).toString());
                if (!configured.optBoolean("ok")) throw new AssertionError("Fixture policy failed: " + configured);
                output.putString("result", "{\"passed\":true,\"mode\":\"yolo\",\"allowRootInYolo\":false}");
                finish(-1, output);
                return;
            }
            JSONObject read = call(open, "reactions/options", "{}");
            if (!read.optBoolean("ok")) throw new AssertionError("Control read did not succeed: " + read);
            int checks = 1;
            if (mode.equals("gateway")) {
                JSONObject result = call("org.agentos.assistant.agent-gateway", "composer/read", new JSONObject().put("threadId", "").toString());
                if (!result.optBoolean("ok")) throw new AssertionError("Signed GUI gateway failed: " + result);
                JSONObject before = result.getJSONObject("result");
                JSONObject written = call("org.agentos.assistant.agent-gateway", "composer/write",
                        new JSONObject().put("threadId", "").put("revision", before.getString("revision"))
                                .put("text", "permission probe draft").toString());
                if (!written.optBoolean("ok")) throw new AssertionError("Signed GUI write failed: " + written);
                JSONObject shared = call(open, "composer/read", new JSONObject().put("threadId", "").toString());
                JSONObject draft = shared.getJSONObject("result");
                if (!"permission probe draft".equals(draft.getString("text")))
                    throw new AssertionError("GUI and open access did not share the same draft");
                JSONObject restored = call("org.agentos.assistant.agent-gateway", "composer/write",
                        new JSONObject().put("threadId", "").put("revision", draft.getString("revision"))
                                .put("text", before.getString("text")).toString());
                if (!restored.optBoolean("ok")) throw new AssertionError("Draft restore failed");
                checks += 4;
                for (String method : new String[]{"readAccount", "readJev"}) {
                    JSONObject onboarding = call("org.agentos.assistant.agent-gateway", method, "{}");
                    if (!onboarding.optBoolean("ok")) throw new AssertionError("Signed onboarding read failed: " + method);
                    JSONObject state = onboarding.getJSONObject("result");
                    if (!state.has(method.equals("readAccount") ? "aiAvailable" : "ready"))
                        throw new AssertionError("Missing authoritative onboarding state: " + method);
                    checks++;
                }
            } else {
                try {
                    call("org.agentos.assistant.agent-gateway", "composer/read", new JSONObject().put("threadId", "").toString());
                    throw new AssertionError("Third-party app reached signature gateway");
                } catch (SecurityException expected) { checks++; }
                for (String operation : new String[]{"plugin/install", "config/mcpServer/reload",
                        "skills/community/install", "mcpServer/tool/call", "thread/queue/submit", "taskFiles/write"}) {
                    // Missing operation parameters make this harmless even if the guard regresses.
                    JSONObject result = call(open, "manageAssistant", new JSONObject().put("operation", operation).toString());
                    if (!"PERMISSION_DENIED".equals(result.optString("code")))
                        throw new AssertionError("Nested operation not denied: " + operation + " " + result);
                    checks++;
                }
                for (String method : new String[]{"composer/submit", "composer/write", "composer/options/write",
                        "composer/plugin/add", "composer/plugin/remove",
                        "requests/respond", "requests/submit", "requests/cancel", "accounts/saveKey",
                        "accounts/removeKey", "accounts/login", "accounts/openMagpie", "accounts/cancel",
                        "accounts/refresh", "manageSystemAi", "setSystemAi", "bindSystemAi", "bindSystemAiModel",
                        "reorderSystemAi", "restoreSystemAi", "deleteSystemAiGroup", "skills/community/install",
                        "jev/status", "jev/connect", "jev/enable", "account/login/start", "account/login/cancel",
                        "capture/read", "capture/request", "capture/accept", "capture/dismiss",
                        "capture/openConversation", "interrupt", "cancelQueued", "readTaskDetail"}) {
                    // Permission must be checked before parsing even malformed inputs.
                    JSONObject result = call(open, method, "{");
                    if (!"PERMISSION_DENIED".equals(result.optString("code")))
                        throw new AssertionError("Sensitive method not denied: " + method + " " + result);
                    checks++;
                }
            }
            output.putString("result", new JSONObject().put("passed", true).put("mode", mode)
                    .put("uid", android.os.Process.myUid()).put("checks", checks).toString());
            finish(-1, output);
        } catch (Throwable failure) {
            output.putString("error", failure.toString());
            finish(0, output);
        }
    }
}
