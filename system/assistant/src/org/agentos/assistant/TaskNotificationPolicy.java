package org.agentos.assistant;

import java.util.Set;
import org.json.JSONObject;

/** Pure projection of a task record into its one notification slot. */
public final class TaskNotificationPolicy {
    private TaskNotificationPolicy() {}

    public enum Kind {
        RUNNING,
        PROPOSAL,
        NEEDS_USER,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    public sealed interface Decision permits Post, Cancel {
        String tag();
        int id();
    }

    public record Post(
            String tag,
            int id,
            Kind kind,
            String title,
            String subText,
            String body,
            boolean ongoing,
            boolean autoCancel,
            String groupKey,
            boolean proposalActions)
            implements Decision {}

    public record Cancel(String tag, int id) implements Decision {}

    private static final Set<String> CLOSED_PROPOSALS = Set.of("Event proposal declined. Nothing was run.",
            "Event proposal expired without an answer. Nothing was run.",
            "This scheduled task was changed or switched off. Nothing was run.");

    /** Why a scheduled task stopped, in the user's language; any other message as it was recorded. */
    private static String body(JSONObject state, boolean zh) {
        String reason = !zh ? "" : switch (state.optString("messageCode")) {
            case "EVENT_NEEDS_PERMISSION" -> "定时任务没有所需权限，未能完成。";
            case "EVENT_NEEDS_SIGN_IN" -> "需要先登录，定时任务未能完成。";
            case "EVENT_NEEDS_CONFIRMATION" -> "需要你确认，定时任务未能完成。";
            case "EVENT_TOOL_FAILED" -> "定时任务没有拿到结果。";
            default -> "";
        };
        return reason.isEmpty() ? state.optString("message") : reason + state.optString("messageDetail");
    }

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
        return decide(taskId, state, nowMs, false);
    }

    public static Decision decide(String taskId, JSONObject state, long nowMs, boolean zh) {
        if (taskId == null || !taskId.matches("[0-9]{1,20}")) throw new IllegalArgumentException("INVALID_TASK_ID");
        String tag = "task-" + taskId;
        if (state.optBoolean("threadRemoved")) return new Cancel(tag, 1);
        String status = state.optString("state");
        boolean eventProposal = state.optBoolean("eventProposal");
        // The installed broker writes declined, expired and withdrawn proposals as cancelled, with these exact messages.
        if (eventProposal && status.equals("cancelled") && CLOSED_PROPOSALS.contains(state.optString("message"))) return new Cancel(tag, 1);
        if (status.equals("needs_user") && state.optLong("snoozeUntil") > nowMs) return new Cancel(tag, 1);
        Kind kind = switch (status) {
            case "running" -> Kind.RUNNING;
            case "needs_user" -> eventProposal ? Kind.PROPOSAL : Kind.NEEDS_USER;
            case "cancelled" -> Kind.CANCELLED;
            case "failed" -> Kind.FAILED;
            case "completed" -> Kind.COMPLETED;
            default -> null; // queued, declined, expired and unknown states are never success.
        };
        if (kind == null) return new Cancel(tag, 1);
        String title = switch (kind) {
            case RUNNING -> zh ? "后台处理中" : "Working in background";
            case PROPOSAL -> zh ? "待你确认" : "New suggestion";
            case NEEDS_USER -> zh ? "需要你确认" : "Needs your input";
            case COMPLETED -> zh ? "已完成" : "Task finished";
            case FAILED -> zh ? "未能完成" : "Couldn't finish task";
            case CANCELLED -> zh ? "已停止" : "Task stopped";
        };
        String subText = switch (kind) {
            case RUNNING -> zh ? "运行中" : "Running";
            case PROPOSAL -> zh ? "建议" : "Suggestion";
            case NEEDS_USER -> zh ? "待处理" : "Action needed";
            case COMPLETED -> zh ? "已完成" : "Completed";
            case FAILED -> zh ? "失败" : "Failed";
            case CANCELLED -> zh ? "已停止" : "Stopped";
        };
        boolean running = kind == Kind.RUNNING;
        return new Post(
                tag,
                1,
                kind,
                title,
                subText,
                running ? state.optString("prompt") : body(state, zh),
                running,
                !running,
                "taku_tasks",
                kind == Kind.PROPOSAL);
    }

    /** Old brokers expire proposals only in the bus, leaving state.json as needs_user. */
    public static JSONObject reconcileProposal(JSONObject state, JSONObject proposal) throws org.json.JSONException {
        JSONObject result = new JSONObject(state.toString());
        if (!state.optBoolean("eventProposal") || !state.optString("state").equals("needs_user")) return result;
        if (proposal == null) return result.put("state", "expired");
        return result.put("snoozeUntil", proposal.optLong("snoozeUntil"));
    }
}
