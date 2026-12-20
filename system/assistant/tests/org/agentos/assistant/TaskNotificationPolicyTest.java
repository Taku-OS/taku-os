package org.agentos.assistant;

import org.json.JSONObject;

public final class TaskNotificationPolicyTest {
    private static int checks;
    private static void check(boolean value) { checks++; if (!value) throw new AssertionError("check " + checks); }
    private static JSONObject state(String status) {
        return new JSONObject().put("state", status).put("prompt", "Task prompt").put("message", "Task message");
    }
    private static TaskNotificationPolicy.Decision decide(JSONObject state) { return TaskNotificationPolicy.decide("123", state, 1000); }
    private static void cancel(JSONObject state) {
        var decision = decide(state);
        check(decision instanceof TaskNotificationPolicy.Cancel);
        check(decision.tag().equals("task-123") && decision.id() == 1);
    }
    private static void post(String status, String title, boolean running) {
        var decision = (TaskNotificationPolicy.Post) decide(state(status));
        check(decision.tag().equals("task-123") && decision.id() == 1);
        check(decision.title().equals(title));
        check(decision.body().equals(running ? "Task prompt" : "Task message"));
        check(decision.ongoing() == running && decision.autoCancel() != running);
        check(decision.groupKey().equals("taku_tasks"));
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
        post("running", "Taku is running in the background", true);
        post("needs_user", "Taku needs your attention", false);
        post("cancelled", "Taku stopped", false);
        post("failed", "Taku execution failed", false);
        post("completed", "Taku completed", false);
        for (String status : new String[]{"declined", "expired", "queued", "unknown", ""}) cancel(state(status));
        cancel(state("needs_user").put("snoozeUntil", 1001));
        for (long until : new long[]{0, 999, 1000}) check(decide(state("needs_user").put("snoozeUntil", until)) instanceof TaskNotificationPolicy.Post);
        cancel(state("cancelled").put("eventProposal", true).put("message", "Event proposal declined. Nothing was run."));
        check(decide(state("cancelled").put("eventProposal", true)) instanceof TaskNotificationPolicy.Post);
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
