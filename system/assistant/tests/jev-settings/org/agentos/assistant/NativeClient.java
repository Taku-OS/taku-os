package org.agentos.assistant;

import java.io.IOException;
import java.util.LinkedList;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only the broker transport is replaced: it serves one catalog to the decision and system AI operations. */
public final class NativeClient {
    static JSONArray catalog = new JSONArray();
    static boolean catalogReachable, decisionsAnswer;
    /** What the next reads of the decision catalog find, before [catalog]; null fails that read. */
    static final LinkedList<JSONArray> nextCatalogs = new LinkedList<>();

    public static JSONObject exchange(JSONObject request) throws Exception {
        switch (request.getString("op") + "/" + request.getString("action")) {
            case "decision/models":
                JSONArray found = !nextCatalogs.isEmpty() ? nextCatalogs.poll() : catalogReachable ? catalog : null;
                if (found == null) throw new IOException("Local Magpie request failed (HTTP 502). Check the service, model, and quota.");
                return new JSONObject().put("models", found);
            case "decision/decide":
                if (!decisionsAnswer) throw new IOException("Local Magpie decision request timed out. Please retry later.");
                return new JSONObject().put("answers", new JSONObject());
            case "systemAi/read":
                return new JSONObject().put("models", catalog);
            default: throw new AssertionError("Unexpected broker request " + request);
        }
    }
}
