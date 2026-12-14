package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Claude Code via the ACP adapter. No login, token import or credentials in IPC. */
final class ClaudeCode {
    private ClaudeCode() {}
    private static volatile AgyAcpRuntime client;

    private static String binary() {
        return new File(AgyAcpPolicy.CLAUDE_BINARY).canExecute()
                ? AgyAcpPolicy.CLAUDE_BINARY : AgyAcpPolicy.CLAUDE_DEV_BINARY;
    }

    static boolean installed() {
        File bridge = new File(binary());
        File cli = new File(bridge.getParentFile(), "claude");
        return AgyGemini.trustedExecutable(bridge) && AgyGemini.trustedExecutable(cli);
    }

    static synchronized AgyAcpRuntime runtime() {
        if (client == null) {
            client = new AgyAcpRuntime(AgyAcpRuntime.PROCESS, binary(),
                    NativeBridge.agySessions.forDriver(AgyAcpSessions.CLAUDE), AgyAcpChat.HOST, System.getenv());
            var reaper = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "claude-acp-idle");
                thread.setDaemon(true);
                return thread;
            });
            reaper.scheduleWithFixedDelay(client::retireIdle, 1, 1, TimeUnit.MINUTES);
        }
        return client;
    }

    static JSONObject status() throws Exception {
        if (!installed()) return new JSONObject().put("installed", false).put("state","missing");
        try {
            JSONObject probe = runtime().claudeStatus();
            return new JSONObject().put("installed", true).put("state", probe.getString("state"))
                    .put("protocolVersion", probe.optInt("protocolVersion"))
                    .put("agentVersion", probe.optString("agentVersion"))
                    .put("loadSession", probe.optBoolean("loadSession"));
        } catch (Exception failure) {
            return new JSONObject().put("installed", true).put("state","unavailable");
        }
    }

    static void requireReady() throws Exception {
        switch (status().getString("state")) {
            case "ready": return;
            case "needs_login": throw new IOException("CLAUDE_SIGN_IN_REQUIRED");
            case "missing": throw new IOException("CLAUDE_NOT_INSTALLED");
            default: throw new IOException("CLAUDE_UNAVAILABLE");
        }
    }

    static boolean ready() throws Exception { return "ready".equals(status().getString("state")); }
    static boolean busy() { return client != null && client.anyRunning(); }
    static String activeTurn(String thread) { return client == null ? "" : client.activeTurn(thread); }
    static void cancel(String thread, String turn) { if (client != null) client.cancel(thread, turn); }
    static void release(String thread) {
        if (client != null) { client.cancel(thread, ""); client.release(thread); }
    }
    static AgyAcpRuntime.Ticket bind(String thread, Object owner) {
        return client == null ? null : client.bind(thread, owner);
    }

    static JSONObject models() throws Exception {
        JSONObject catalog = runtime().catalog();
        JSONArray data = AgyAcpChat.composerCatalog(catalog.optJSONArray("models"),
                catalog.optJSONArray("efforts"), catalog.optString("currentModel"), catalog.optString("currentEffort"));
        if (data.length() == 0) data.put(new JSONObject().put("model", "default")
                .put("displayName", "Claude Code").put("isDefault", true));
        return new JSONObject().put("data", data).put("nextCursor", JSONObject.NULL);
    }
}
