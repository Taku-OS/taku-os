package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Explicit changes to one chat run in the broker's serialized inbox. The Android send
 * reservation and both settings entry points also share ComposerOptions' monitor.
 * Model connection is independent: changing a thread never reconfigures Magpie.
 */
final class RuntimeSwitch {
    private RuntimeSwitch() {}

    static JSONObject control(JSONObject input) throws Exception {
        String thread = input.getString("threadId");
        if (!AgyAcpSessions.validThread(thread)) throw new IOException("INVALID_THREAD_ID");
        AgyAcpSessions bindings = NativeBridge.agySessions;
        if (SessionRemovalRuntime.pending(thread) || !bindings.removal(thread).isEmpty())
            throw new IOException("THREAD_REMOVED");
        String target = input.optString("runtime");
        if (target.isEmpty()) {
            JSONObject info = AgyGemini.read(false);
            return bindings.selection(thread)
                    .put("choices", new JSONArray().put(AgyAcpSessions.CODEX).put(AgyAcpSessions.AGY).put(AgyAcpSessions.CLAUDE))
                    .put("claude", ClaudeCode.status())
                    .put("agyStatus", info.optString("state"))
                    .put("codexConnection", ModelConnection.codexRoute());
        }
        if (!Set.of(AgyAcpSessions.CODEX, AgyAcpSessions.AGY, AgyAcpSessions.CLAUDE).contains(target))
            throw new IOException("INVALID_RUNTIME");
        String revision = input.getString("expectedRevision");
        JSONObject current = bindings.selection(thread);
        if (!revision.equals(current.getString("revision"))) throw new IOException("RUNTIME_CHANGED");
        if (target.equals(current.getString("runtime"))) return current;
        requireIdle(thread);
        if (!input.optBoolean("shareHistory")) throw new IOException("HISTORY_CONSENT_REQUIRED");
        AgyAcpChat.ensureView(thread);
        JSONObject view = AgentViews.snapshot(thread);
        if (view == null || !thread.equals(view.getString("id"))) throw new IOException("THREAD_UNAVAILABLE");
        // The public ID must be backed by a real Codex thread. Never offer an unrelated
        // Codex thread as a continuation of a stand-alone legacy ACP conversation.
        if (bindings.acp(thread) && !bindings.shared(thread)) throw new IOException("THREAD_NOT_PORTABLE");
        String model = "";
        if (AgyAcpSessions.isAcp(target)) {
            if (target.equals(AgyAcpSessions.CLAUDE)) ClaudeCode.requireReady();
            else model = AgyGemini.prepareUse("");
            if (!bindings.acp(thread)) requireNoQueue(thread);
        } else {
            CodexAppServer server = CodexAppServer.shared();
            if (!server.signedIn()) throw new IOException("CODEX_SIGN_IN_REQUIRED");
            server.verifyThread(thread);
        }
        // RPC preflight can pump completion events. Recheck with the new view before committing.
        requireIdle(thread);
        AgyAcpChat.ensureView(thread);
        view = AgentViews.snapshot(thread);
        if (view == null) throw new IOException("THREAD_UNAVAILABLE");
        String tail = RuntimeHistory.tail(view);
        // A workspace receipt can arrive on another socket during preflight. Keep the
        // last admission check and store update atomic with respect to queue/reserve.
        synchronized (NativeBridge.admissions) {
            NativeBridge.admissions.requireSwitchable(thread);
            return bindings.select(thread, target, revision, model, tail);
        }
    }

    private static void requireIdle(String thread) throws Exception {
        if (ModelConnection.busy() || SessionRemovalRuntime.pending(thread)) throw new IOException("RUNTIME_BUSY");
        try (CleanupWork.Held held = NativeBridge.lock()) {
            if (!NativeBridge.requests.isEmpty() || !NativeBridge.agyAnswers.isEmpty()
                    || !NativeBridge.phoneWorkers.isEmpty()) throw new IOException("RUNTIME_BUSY");
            NativeBridge.admissions.requireSwitchable(thread);
        }
    }

    private static void requireNoQueue(String thread) throws Exception {
        CodexAppServer server = CodexAppServer.shared();
        if (server.isNewThread(thread)) return;
        JSONObject params = new JSONObject().put("threadId", thread);
        JSONObject queue = server.call("thread/queue/list", params, 5000);
        if (queue.getJSONArray("data").length() != 0) throw new IOException("RUNTIME_BUSY");
        JSONObject goal = server.call("thread/goal/get", params, 5000).optJSONObject("goal");
        if (goal != null && "active".equals(goal.optString("status"))) throw new IOException("RUNTIME_BUSY");
    }

    static String recap(String thread, boolean fresh) throws Exception {
        AgyAcpSessions bindings = NativeBridge.agySessions;
        if (!bindings.shared(thread) || (!fresh && !bindings.needsRecap(thread))) return "";
        JSONObject view = AgentViews.snapshot(thread);
        if (view == null) throw new IOException("HISTORY_UNAVAILABLE");
        return RuntimeHistory.recap(view, fresh ? "" : bindings.cursor(thread),
                turn -> AgentViews.readableTurn(thread, turn));
    }
}
