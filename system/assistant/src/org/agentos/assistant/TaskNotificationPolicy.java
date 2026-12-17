package org.agentos.assistant;

import org.json.JSONObject;

/** Pure projection of a task record into its one notification slot. */
public final class TaskNotificationPolicy {
    private TaskNotificationPolicy() {}

    public sealed interface Decision permits Post, Cancel {
        String tag();
        int id();
    }
    public record Post(String tag, int id, String title, String body, boolean ongoing,
                       boolean autoCancel, String groupKey) implements Decision {}
    public record Cancel(String tag, int id) implements Decision {}

    public static Decision decide(String taskId, JSONObject state, long nowMs) {
        if (taskId == null || !taskId.matches("[0-9]{1,20}")) throw new IllegalArgumentException("INVALID_TASK_ID");
        String tag = "task-" + taskId;
        String status = state.optString("state");
        // The installed broker writes declined proposals as cancelled, with this exact message.
        if (state.optBoolean("eventProposal") && status.equals("cancelled")
                && state.optString("message").equals("Event proposal declined. Nothing was run.")) return new Cancel(tag, 1);
        if (status.equals("needs_user") && state.optLong("snoozeUntil") > nowMs) return new Cancel(tag, 1);
        String title = switch (status) {
            case "running" -> "Taku is running in the background";
            case "needs_user" -> "Taku needs your attention";
            case "cancelled" -> "Taku stopped";
            case "failed" -> "Taku execution failed";
            case "completed" -> "Taku completed";
            default -> null; // queued, declined, expired and unknown states are never success.
        };
        if (title == null) return new Cancel(tag, 1);
        boolean running = status.equals("running");
        return new Post(tag, 1, title, state.optString(running ? "prompt" : "message"),
                running, !running, "taku_tasks");
    }

    /** Old brokers expire proposals only in the bus, leaving state.json as needs_user. */
    public static JSONObject reconcileProposal(JSONObject state, JSONObject proposal) throws org.json.JSONException {
        JSONObject result = new JSONObject(state.toString());
        if (!state.optBoolean("eventProposal") || !state.optString("state").equals("needs_user")) return result;
        if (proposal == null) return result.put("state", "expired");
        return result.put("snoozeUntil", proposal.optLong("snoozeUntil"));
    }
}
