package org.agentos.lab;

import org.json.JSONObject;

/**
 * How far the user's word reaches for a binding, or for one of its runs, right now. Every write compares
 * this before and after, and every tool call of an event turn is decided by it, so there is no second
 * reading of `authorization`, `permissionMode` and `executionScope` anywhere.
 *
 * <p>{@code autoWake}: turns start without asking. {@code auto}: the exact calls that need no question
 * ({@link EventExecutionScope}). {@code askable}: any other action may be asked for, one card per call.
 * A `readOnly` grant carries its scope and asks for nothing; an `ask` grant ignores the scope and asks
 * every time. Nothing here can express `full`.
 */
record EventReach(boolean autoWake, JSONObject auto, boolean askable) {
    /** Nothing was allowed, or it no longer stands. */
    static final EventReach NONE = new EventReach(false, null, false);

    /** The reach in force for a stored binding, or for a wake the user allowed and that has not ended. */
    static EventReach of(JSONObject held) throws Exception {
        boolean wake = held.has("taskId");
        boolean allowed = wake ? WakeState.ALLOWED.contains(held.getString("state"))
                : held.optBoolean("enabled", true) && "preauthorized".equals(held.optString("authorization"));
        return allowed ? granted(mode(held), held.opt("executionScope")) : NONE;
    }

    /** What a yes to this mode and scope allows. */
    static EventReach granted(String mode, Object scope) throws Exception {
        boolean ask = "ask".equals(mode);
        return new EventReach(true, EventExecutionScope.parse(ask ? null : scope), ask);
    }

    /** The permission mode a binding or a wake carries: a wake's own, else its binding's. Anything unknown only reads. */
    static String mode(JSONObject held) {
        JSONObject binding = held.optJSONObject("binding");
        String mode = held.optString("permissionMode", binding == null ? "" : binding.optString("permissionMode"));
        return ProactiveEventBus.PERMISSION_MODES.contains(mode) ? mode : "readOnly";
    }

    /** Whether everything {@code other} allows is allowed here too. */
    boolean covers(EventReach other) throws Exception {
        return (autoWake || !other.autoWake) && (askable || !other.askable) && EventExecutionScope.covers(auto, other.auto);
    }

    /** Whether exactly this call runs without a question. */
    boolean permits(String tool, JSONObject arguments) throws Exception { return EventExecutionScope.permits(auto, tool, arguments); }
}
