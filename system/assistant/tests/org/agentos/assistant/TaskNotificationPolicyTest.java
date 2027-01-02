package org.agentos.assistant;

import org.json.JSONObject;

public final class TaskNotificationPolicyTest {
    private static int checks;
    private static void check(boolean value) { checks++; if (!value) throw new AssertionError("check " + checks); }
    private static JSONObject state(String status) {
        return new JSONObject().put("state", status).put("prompt", "Task prompt").put("message", "Task message");
    }
    private static TaskNotificationPolicy.Decision decide(JSONObject state) { return TaskNotificationPolicy.decide("123", state, 1000); }
    private static TaskNotificationPolicy.Decision decideZh(JSONObject state) { return TaskNotificationPolicy.decide("123", state, 1000, true); }
    private static void cancel(JSONObject state) {
        var decision = decide(state);
        check(decision instanceof TaskNotificationPolicy.Cancel);
        check(decision.tag().equals("task-123") && decision.id() == 1);
    }
    private static void post(JSONObject state, TaskNotificationPolicy.Kind kind, String title, String subText,
                             boolean running, boolean proposalActions) {
        var decision = (TaskNotificationPolicy.Post) decide(state);
        check(decision.tag().equals("task-123") && decision.id() == 1);
        check(decision.kind() == kind);
        check(decision.title().equals(title));
        check(decision.subText().equals(subText));
        check(decision.body().equals(running ? "Task prompt" : "Task message"));
        check(decision.ongoing() == running && decision.autoCancel() != running);
        check(decision.groupKey().equals("taku_tasks"));
        check(decision.proposalActions() == proposalActions);
    }
    private static void postZh(JSONObject state, TaskNotificationPolicy.Kind kind, String title, String subText,
                               boolean running, boolean proposalActions) {
        var decision = (TaskNotificationPolicy.Post) decideZh(state);
        check(decision.kind() == kind);
        check(decision.title().equals(title));
        check(decision.subText().equals(subText));
        check(decision.ongoing() == running && decision.autoCancel() != running);
        check(decision.proposalActions() == proposalActions);
    }
    public static void main(String[] args) throws Exception {
        check(TaskNotificationPolicy.taskId("task-123", 1).equals("123"));
        check(TaskNotificationPolicy.matchesThread("task-123", 1, "thread-a", "thread-a"));
        check(!TaskNotificationPolicy.matchesThread("task-123", 1, "thread-b", "thread-a"));
        check(!TaskNotificationPolicy.matchesThread("task-123", 1, null, "thread-a"));
        check(!TaskNotificationPolicy.matchesThread("task-123", 1, "", ""));
        check(!TaskNotificationPolicy.matchesThread("task-123", 1, null, null));
        check(TaskNotificationPolicy.missingTask("task-123", 1, false));
        check(!TaskNotificationPolicy.missingTask("task-123", 1, true));
        for (String tag : new String[]{null, "", "media-delivery-123", "workspace-revocation-123", "task-", "task-../123", "task-123456789012345678901"}) {
            check(TaskNotificationPolicy.taskId(tag, 1) == null);
            check(!TaskNotificationPolicy.matchesThread(tag, 1, "thread-a", "thread-a"));
            check(!TaskNotificationPolicy.missingTask(tag, 1, false));
        }
        for (int id : new int[]{0, 42, 2}) {
            check(!TaskNotificationPolicy.matchesThread("task-123", id, "thread-a", "thread-a"));
            check(!TaskNotificationPolicy.missingTask("task-123", id, false));
        }
        for (String status : new String[]{"running", "completed", "failed", "needs_user", "cancelled"})
            cancel(state(status).put("threadRemoved", true));
        var first = TaskNotificationPolicy.decide("123", state("running"), 1000);
        var second = TaskNotificationPolicy.decide("124", state("running"), 1000);
        check(!first.tag().equals(second.tag())); check(first.id() == second.id());
        // No hash or integer truncation, including IDs larger than Long.MAX_VALUE.
        check(TaskNotificationPolicy.decide("99999999999999999999", state("completed"), 1000).tag().equals("task-99999999999999999999"));

        // English copy, kinds, subText and proposal action gating
        post(state("running"), TaskNotificationPolicy.Kind.RUNNING, "Working in background", "Running", true, false);
        post(state("needs_user").put("eventProposal", true), TaskNotificationPolicy.Kind.PROPOSAL, "New suggestion", "Suggestion", false, true);
        post(state("needs_user"), TaskNotificationPolicy.Kind.NEEDS_USER, "Needs your input", "Action needed", false, false);
        post(state("cancelled"), TaskNotificationPolicy.Kind.CANCELLED, "Task stopped", "Stopped", false, false);
        post(state("failed"), TaskNotificationPolicy.Kind.FAILED, "Couldn't finish task", "Failed", false, false);
        post(state("completed"), TaskNotificationPolicy.Kind.COMPLETED, "Task finished", "Completed", false, false);

        // Chinese copy
        postZh(state("running"), TaskNotificationPolicy.Kind.RUNNING, "后台处理中", "运行中", true, false);
        postZh(state("needs_user").put("eventProposal", true), TaskNotificationPolicy.Kind.PROPOSAL, "待你确认", "建议", false, true);
        postZh(state("needs_user"), TaskNotificationPolicy.Kind.NEEDS_USER, "需要你确认", "待处理", false, false);
        postZh(state("cancelled"), TaskNotificationPolicy.Kind.CANCELLED, "已停止", "已停止", false, false);
        postZh(state("failed"), TaskNotificationPolicy.Kind.FAILED, "未能完成", "失败", false, false);
        postZh(state("completed"), TaskNotificationPolicy.Kind.COMPLETED, "已完成", "已完成", false, false);

        for (String status : new String[]{"declined", "expired", "queued", "unknown", ""}) cancel(state(status));
        cancel(state("needs_user").put("snoozeUntil", 1001));
        for (long until : new long[]{0, 999, 1000}) check(decide(state("needs_user").put("snoozeUntil", until)) instanceof TaskNotificationPolicy.Post);
        cancel(state("cancelled").put("eventProposal", true).put("message", "Event proposal declined. Nothing was run."));
        cancel(state("cancelled").put("eventProposal", true).put("messageCode", "EVENT_PROPOSAL_EXPIRED").put("message", "Event proposal expired without an answer. Nothing was run."));
        // A schedule the user switched off takes its waiting proposal's notification with it.
        cancel(state("cancelled").put("eventProposal", true).put("message", "This scheduled task was changed or switched off. Nothing was run."));
        check(decide(state("cancelled").put("eventProposal", true)) instanceof TaskNotificationPolicy.Post);
        // A scheduled task that stopped says why, in the user's language, with the detail it recorded.
        JSONObject blocked = state("needs_user").put("messageCode", "EVENT_NEEDS_SIGN_IN")
                .put("message", "This scheduled task needs you to sign in first. Example app").put("messageDetail", "Example app");
        check(((TaskNotificationPolicy.Post) TaskNotificationPolicy.decide("123", blocked, 1000, true)).body().equals("需要先登录，定时任务未能完成。Example app"));
        check(((TaskNotificationPolicy.Post) TaskNotificationPolicy.decide("123", blocked, 1000, false)).body().equals("This scheduled task needs you to sign in first. Example app"));
        check(decide(state("cancelled").put("message", "Event proposal declined. Nothing was run.")) instanceof TaskNotificationPolicy.Post);
        // B updates while A waits for a broker expiry. Do not push back A's alarm,
        // even if Android is still batching delivery after the original deadline.
        long due = TaskNotificationPolicy.nextCheck(0, 1_000, true);
        check(due == 61_000);
        for (long tick : new long[] {31_000, 61_000, 91_000})
            check(TaskNotificationPolicy.nextCheck(due, tick, true) == due);
        check(TaskNotificationPolicy.nextCheck(0, 91_000, true) == 151_000);
        // An unavailable initial snapshot cannot tell us whether tasks are still visible.
        long retry = TaskNotificationPolicy.retryCheck(0, due, 0);
        check(retry == due + 15_000);
        check(TaskNotificationPolicy.retryCheck(0, retry, 1) == retry + 30_000);
        check(TaskNotificationPolicy.retryCheck(0, retry, 2) == retry + 60_000);
        check(TaskNotificationPolicy.retryCheck(0, retry, 3) == 0);
        check(TaskNotificationPolicy.retryCheck(due + 100, due, 0) == due + 100);
        check(TaskNotificationPolicy.retryCheck(due + 60_000, due, 0) == retry);
        check(TaskNotificationPolicy.retryCheck(due + 100, due, 3) == due + 100);
        check(TaskNotificationPolicy.nextCheck(0, retry, true) == retry + 60_000);
        check(TaskNotificationPolicy.nextCheck(0, retry, false) == 0);
        check(!TaskNotificationPolicy.needsRefresh(true, false, state("running")));
        for (String status : new String[]{"completed", "failed", "cancelled", "needs_user"}) {
            check(TaskNotificationPolicy.needsRefresh(true, false, state(status)));
            check(!TaskNotificationPolicy.needsRefresh(false, false, state(status)));
        }
        check(TaskNotificationPolicy.needsRefresh(false, true, state("needs_user")));
        check(TaskNotificationPolicy.needsRefresh(true, false, state("running").put("threadRemoved", true)));
        check(TaskNotificationPolicy.nextCheck(due, 31_000, false) == 0);
        JSONObject proposalState = state("needs_user").put("eventProposal", true);
        cancel(TaskNotificationPolicy.reconcileProposal(proposalState, null));
        check(proposalState.getString("state").equals("needs_user")); // projection never mutates authoritative input
        cancel(TaskNotificationPolicy.reconcileProposal(proposalState, new JSONObject().put("snoozeUntil", 2000)));
        check(decide(TaskNotificationPolicy.reconcileProposal(proposalState, new JSONObject().put("state", "proposed"))) instanceof TaskNotificationPolicy.Post);
        // The bus removes snoozeUntil when resurfacing; an old disk timestamp cannot suppress it.
        check(decide(TaskNotificationPolicy.reconcileProposal(new JSONObject(proposalState.toString()).put("snoozeUntil", 2000), new JSONObject())) instanceof TaskNotificationPolicy.Post);
        check(decide(TaskNotificationPolicy.reconcileProposal(state("needs_user"), null)) instanceof TaskNotificationPolicy.Post);
        check(decide(TaskNotificationPolicy.reconcileProposal(state("running").put("eventProposal", true), null)) instanceof TaskNotificationPolicy.Post);
        for (String invalid : new String[]{null, "", "../123", "abc", "1-2", "123456789012345678901"}) {
            try { TaskNotificationPolicy.decide(invalid, state("completed"), 1000); throw new AssertionError("accepted invalid ID"); }
            catch (IllegalArgumentException expected) { checks++; }
        }
        System.out.println("TaskNotificationPolicyTest: " + checks + " checks passed");
    }
}
