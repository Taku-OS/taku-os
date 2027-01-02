package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import org.json.JSONObject;

/** Queue admission and startup shared by every TaskBroker job; commands are device adapters. */
final class TaskExecution {
    interface Command { String run(String... args) throws Exception; }

    static void run(File dir, Command command) throws Exception {
        if (!new File(dir, "ready").isFile() || new File(dir, "done").exists()) return;
        JSONObject r = new JSONObject(TaskBroker.read(new File(dir, "request.json")));
        if ("agent_control".equals(r.optString("kind"))) {
            CodexAppServer.control(dir, r);
            return;
        }
        // Event wakes acquire managed screens on demand. Ordinary composer turns still
        // need backgroundDisplayId for native builds, without a foreground capture.
        boolean chat = r.has("conversationId");
        boolean event = chat && EventTurn.isEvent(r);
        if (new File(dir, "cancel").exists() || event && !ProactiveEvents.admitShared(r)) {
            CodexAppServer.finishTask(dir, r, "cancelled", "Cancelled before execution.");
            TaskBroker.notifyUser(r.getString("id"));
            return;
        }
        FeedTurns.started.accept(r);
        TaskBroker.state(dir, r, "running", event ? "Taku is working. You can continue using your phone."
                : "Preparing the independent execution screen…");
        TaskBroker.notifyUser(r.getString("id"));
        r.put("displayId", "");
        // A registered share is a native transaction. Never pass it to a planning turn,
        // including on validation failure, cancellation or uncertain delivery.
        if (r.has("pollSendIntentId")) {
            NativePollTask.run(dir, r);
            TaskBroker.notifyUser(r.getString("id"));
            return;
        }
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
