package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import org.json.JSONObject;

/** Queue admission and startup shared by every TaskBroker job; commands are device adapters. */
final class TaskExecution {
    interface Command { String run(String... args) throws Exception; }

    // Older builds left terminal RPCs marked queued. Trust only an atomic
    // response for an agent_control request. Never replay it or expire a chat.
    static void reconcileControl(File dir) throws Exception {
        File response = new File(dir, "response.json");
        if (!response.isFile()) return;
        JSONObject status = new JSONObject(TaskBroker.read(new File(dir, "state.json")));
        if (!"queued".equals(status.optString("state")) && new File(dir, "done").exists()) return;
        JSONObject request = new JSONObject(TaskBroker.read(new File(dir, "request.json")));
        if (!"agent_control".equals(request.optString("kind"))) return;
        CodexAppServer.completeControl(dir, request, new JSONObject(TaskBroker.read(response)));
    }

    static void run(File dir, Command command) throws Exception {
        if (!new File(dir, "ready").isFile() || new File(dir, "done").exists()) return;
        JSONObject r = new JSONObject(TaskBroker.read(new File(dir, "request.json")));
        if ("agent_control".equals(r.optString("kind"))) {
            CodexAppServer.control(dir, r);
            return;
        }
        if (new File(dir, "cancel").exists()) {
            TaskBroker.state(dir, r, "cancelled", "Cancelled before execution.");
            CodexAppServer.writePanelCompletion(dir, r, "cancelled");
            TaskBroker.finish(dir, "cancelled");
            TaskBroker.notifyUser(r.getString("id"));
            return;
        }
        // Event wakes acquire managed screens on demand. Ordinary composer turns still
        // need backgroundDisplayId for native builds, without a foreground capture.
        boolean chat = r.has("conversationId");
        boolean event = chat && r.optJSONObject("eventWake") != null;
        TaskBroker.state(dir, r, "running", event ? "Taku is working. You can continue using your phone."
                : "Preparing the independent execution screen…");
        TaskBroker.notifyUser(r.getString("id"));
        r.put("displayId", "");
        if (!event) {
            Thread.sleep(700);
            if (!chat) {
                File contextImage = new File(dir, "context.png");
                command.run("/system/bin/screencap", "-p", contextImage.getPath());
                r.put("screenshot", contextImage.getPath());
            }
            command.run("/system_ext/bin/phone-display", "start");
            String id = command.run("/system_ext/bin/phone-display", "id").trim();
            if (!id.matches("[1-9][0-9]*")) throw new IOException("invalid virtual display ID");
            TaskBroker.write(new File(dir, "display.id"), id);
            TaskBroker.write(new File(dir, "activity-before.txt"), command.run("/system/bin/dumpsys", "activity", "activities"));
            r.put("displayId", id);
        }
        String conv = r.optString("conversationId");
        boolean useAcp = conv.isEmpty() ? !RuntimeManager.isActiveCodex() : !RuntimeManager.isCodexThread(conv);
        if (useAcp) RuntimeManager.runAcpTask(dir, r);
        else CodexAppServer.run(dir, r);
        TaskBroker.notifyUser(r.getString("id"));
    }
}
