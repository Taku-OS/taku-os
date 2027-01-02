package org.agentos.lab;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONObject;

/**
 * The event task the broker is running, tied to its exact conversation and turn. Every runtime binds it
 * when the turn starts and settles it when the turn ends; in between the tool gate asks it how far the
 * user's word reaches for a call, and it collects the receipts {@link EventOutcome} judges. TaskBroker runs
 * one task at a time, so there is at most one.
 */
final class EventTurn {
    private static volatile EventTurn current;

    private final String taskId, threadId, turnId;
    private final EventOutcome outcome = new EventOutcome();
    private final Map<String, JSONObject> calls = new ConcurrentHashMap<>();
    private final java.util.Set<String> refused = ConcurrentHashMap.newKeySet(), asking = ConcurrentHashMap.newKeySet();

    private EventTurn(String taskId, String threadId, String turnId) {
        this.taskId = taskId;
        this.threadId = threadId;
        this.turnId = turnId;
    }

    static boolean isEvent(JSONObject request) { return request.optJSONObject("eventWake") != null; }

    static void bind(JSONObject request, String threadId, String turnId) {
        current = isEvent(request) ? new EventTurn(request.optString("id"), threadId, turnId) : null;
    }

    static void end() { current = null; }

    private static EventTurn of(String threadId, String turnId) {
        EventTurn turn = current;
        return turn != null && turn.threadId.equals(threadId) && turn.turnId.equals(turnId) ? turn : null;
    }

    /** Whether this call belongs to the event turn that is running. */
    static boolean owns(JSONObject call) { return of(call.optString("threadId"), call.optString("turnId")) != null; }

    /** How far the user's word reaches for this call now, from the committed bus state on every ask. Nothing once its turn or its grant ended. */
    static EventReach reach(JSONObject call) {
        EventTurn turn = of(call.optString("threadId"), call.optString("turnId"));
        if (turn == null) return EventReach.NONE;
        try { return ProactiveEvents.shared().bus.turnReach(turn.taskId, turn.threadId); }
        catch (Exception unavailable) { return EventReach.NONE; }
    }

    static void called(Object id, JSONObject call) {
        EventTurn turn = of(call.optString("threadId"), call.optString("turnId"));
        if (turn != null) turn.calls.put(String.valueOf(id), call);
    }

    /** The permission gate is about to refuse this call. */
    static void refused(Object id) {
        EventTurn turn = current;
        if (turn != null && turn.calls.containsKey(String.valueOf(id))) turn.refused.add(String.valueOf(id));
    }

    /** The user is being asked to confirm this call. */
    static void asking(Object id) {
        EventTurn turn = current;
        if (turn != null && turn.calls.containsKey(String.valueOf(id))) turn.asking.add(String.valueOf(id));
    }

    /** The user said yes to this call; its own result still follows. */
    static void approved(Object id) {
        EventTurn turn = current;
        JSONObject call = turn == null ? null : turn.calls.get(String.valueOf(id));
        if (call != null) turn.outcome.approved(call);
    }

    /** The user wants this call changed. That is its whole receipt: the reply the runtime gets is not a failure of the tool. */
    static void modified(Object id, String confirmationId) throws Exception {
        EventTurn turn = current;
        JSONObject call = turn == null ? null : turn.take(id);
        if (call != null) turn.outcome.modified(call, confirmationId);
    }

    private JSONObject take(Object id) {
        asking.remove(String.valueOf(id));
        return calls.remove(String.valueOf(id));
    }

    static void answered(Object id, JSONObject result) throws Exception {
        EventTurn turn = current;
        JSONObject call = turn == null ? null : turn.take(id);
        if (call != null) turn.outcome.answered(call, result, turn.refused.remove(String.valueOf(id)));
    }

    /** A tool the runtime ran itself. [obstacle] is null when it returned a result ({@link EventOutcome#judge}). */
    static void item(String threadId, String turnId, String name, Object arguments, EventOutcome.Obstacle obstacle) throws Exception {
        EventTurn turn = of(threadId, turnId);
        if (turn != null) turn.outcome.item(name, arguments, obstacle);
    }

    /** The running turn says what only the user can resolve. Any other conversation or turn has nothing to report. */
    static void report(String threadId, EventOutcome.Obstacle obstacle, String detail) {
        EventTurn turn = current;
        if (turn == null || !turn.threadId.equals(threadId)) throw new IllegalStateException("EVENT_WAKE_NOT_RUNNING");
        turn.outcome.report(obstacle, detail);
    }

    /**
     * What a turn its runtime reports as {@code state} reached, by its receipts. Every terminal record then
     * goes through {@link #conclude}.
     */
    static EventOutcome.Verdict settle(JSONObject request, String state, String message) throws Exception {
        EventTurn turn = current;
        // The automatic reminders conversation is hidden and judges its own turns (FeedTurns).
        if (!state.equals("completed") || turn == null || !turn.taskId.equals(request.optString("id")) || request.optBoolean("feedAgent"))
            return new EventOutcome.Verdict(state, message);
        for (String id : turn.asking) {
            JSONObject call = turn.calls.get(id);
            if (call != null) turn.outcome.unanswered(call);
        }
        return turn.outcome.verdict(message);
    }

    /**
     * The last step before any terminal record of a task is written, in every runtime and on every path.
     * The bus stores the first conclusion of an event task for good, a withdrawn one as cancelled, and
     * every later call gets that one back.
     */
    static EventOutcome.Verdict conclude(JSONObject request, String state, String message) throws Exception {
        EventOutcome.Verdict reached = new EventOutcome.Verdict(state, message);
        return isEvent(request) ? ProactiveEvents.concludeShared(request.getString("id"), reached) : reached;
    }
}
