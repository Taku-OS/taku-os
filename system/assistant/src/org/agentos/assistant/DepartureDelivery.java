package org.agentos.assistant;

import org.json.JSONObject;

/** Replaceable delivery boundary; state is committed only after each independently retryable effect succeeds. */
interface DepartureDelivery {
    void card(JSONObject state) throws Exception;
    void retract(long eventId) throws Exception;
    JSONObject publish(JSONObject state) throws Exception;
    void notify(JSONObject state) throws Exception;
    boolean dismissed(long eventId) throws Exception;
}
