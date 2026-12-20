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

    /** Only our per-task slot; never a media, shortcut, workspace or group-summary notice. */
    public static String taskId(String tag, int id) {
        return id == 1 && tag != null && tag.matches("task-[0-9]{1,20}") ? tag.substring(5) : null;
    }

    public static boolean matchesThread(String tag, int id, String notificationThread, String removedThread) {
        return taskId(tag, id) != null && removedThread != null && !removedThread.isEmpty()
                && removedThread.equals(notificationThread);
    }

    public static boolean missingTask(String tag, int id, boolean directoryExists) {
        return taskId(tag, id) != null && !directoryExists;
    }

    // A due alarm may still be batched by Android. Only its receiver consumes the deadline.
    public static long nextCheck(long armedAt, long now, boolean visibleTasks) {
        if (!visibleTasks) return 0;
        return armedAt > 0 ? armedAt : now + 60_000L;
    }

    /** Retry an unavailable notification service at 15, 30 and 60 seconds without delaying another check. */
    public static long retryCheck(long armedAt, long now, int attempt) {
        if (attempt < 0 || attempt >= 3) return armedAt;
        long retryAt = now + (15_000L << attempt);
        return armedAt > 0 ? Math.min(armedAt, retryAt) : retryAt;
    }

    /** Only compare slots still visible after the bus read. A missed terminal update ends an ongoing slot. */
    public static boolean needsRefresh(boolean ongoing, boolean sameProposal, JSONObject state) {
        return state.optBoolean("threadRemoved") || sameProposal
                || (ongoing && !"running".equals(state.optString("state")));
    }

    public static Decision decide(String taskId, JSONObject state, long nowMs) {
        if (taskId == null || !taskId.matches("[0-9]{1,20}")) throw new IllegalArgumentException("INVALID_TASK_ID");
        String tag = "task-" + taskId;
        if (state.optBoolean("threadRemoved")) return new Cancel(tag, 1);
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
