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
        if (new File(dir, "cancel").exists()) {
            TaskBroker.state(dir, r, "cancelled", "Cancelled before execution.");
            CodexAppServer.writePanelCompletion(dir, r, "cancelled");
            TaskBroker.finish(dir, "cancelled");
            TaskBroker.notifyUser(r.getString("id"));
            return;
        }
        // Conversation tasks (including confirmed event proposals) use MCP/native tools and
        // acquire managed screens only when needed. A legacy SurfaceFlinger/display failure
        // must not prevent a screen-free turn from starting.
        boolean chat = r.has("conversationId");
        TaskBroker.state(dir, r, "running", chat ? "Taku is working. You can continue using your phone."
                : "Preparing the independent execution screen…");
        TaskBroker.notifyUser(r.getString("id"));
        r.put("displayId", "");
        if (!chat) {
            Thread.sleep(700);
            File contextImage = new File(dir, "context.png");
            command.run("/system/bin/screencap", "-p", contextImage.getPath());
            r.put("screenshot", contextImage.getPath());
            command.run("/system_ext/bin/phone-display", "start");
            String id = command.run("/system_ext/bin/phone-display", "id").trim();
            if (!id.matches("[1-9][0-9]*")) throw new IOException("invalid virtual display ID");
            TaskBroker.write(new File(dir, "display.id"), id);
            TaskBroker.write(new File(dir, "activity-before.txt"), command.run("/system/bin/dumpsys", "activity", "activities"));
            r.put("displayId", id);
        }
        CodexAppServer.run(dir, r);
        TaskBroker.notifyUser(r.getString("id"));
    }
}
