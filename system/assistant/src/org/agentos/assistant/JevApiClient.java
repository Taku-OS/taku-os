package org.agentos.assistant;

import org.json.JSONObject;

/** UID-scoped in-memory bridge to phone-local Magpie. No provider HTTP or credentials. */
final class JevApiClient {
    JSONObject models(Deadline deadline) throws Exception {
        return NativeClient.exchangeWhole(new JSONObject().put("op", "decision").put("action", "models"), deadline);
    }
    JSONObject importLegacy(String key, Deadline deadline) throws Exception {
        return NativeClient.exchangeWhole(new JSONObject().put("op", "decision")
                .put("action", "importLegacy").put("key", key), deadline);
    }
    JSONObject decide(String model, Object state, JSONObject questions, boolean authorized) throws Exception {
        return decide(model, state, questions, authorized, null);
    }
    /** [beforeWrite] is asked once connected, right before the state is sent. */
    JSONObject decide(String model, Object state, JSONObject questions, boolean authorized, NativeClient.BeforeWrite beforeWrite) throws Exception {
        if (!authorized) throw new SecurityException("Confirm this page analysis first.");
        return NativeClient.exchange(decision(model, state, questions), beforeWrite);
    }
    JSONObject testConnection(String model, Deadline deadline) throws Exception {
        JSONObject questions = new JSONObject().put("reachable", new JSONObject().put("type", "noul")
                .put("instructions", "Does this synthetic connection test mention Jev?"));
        return NativeClient.exchangeWhole(decision(model, new JSONObject().put("text", "Jev connection test."), questions), deadline);
    }
    private static JSONObject decision(String model, Object state, JSONObject questions) throws Exception {
        return new JSONObject().put("op", "decision").put("action", "decide")
                .put("model", model).put("state", state).put("questions", questions).put("authorized", true);
    }
}
