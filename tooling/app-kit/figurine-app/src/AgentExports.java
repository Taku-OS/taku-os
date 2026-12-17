package org.agentos.generated.figurine;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * STL exports the Agent asks for. They run in the open viewer, through the same pipeline as the
 * export button; this keeps which viewer is open and what became of each request, as the viewer's
 * export worker settles it.
 */
final class AgentExports {
    static final String CLOSED = "closed", LOADING = "loading", READY = "ready", UNAVAILABLE = "model_unavailable";
    // Results of the most recent requests, enough for an Agent polling a few exports.
    private static final int KEPT = 32;

    /** The open viewer. */
    interface Viewer {
        /** loading, ready or model_unavailable. */
        String state();

        /** Starts exporting the current settings for request [id] and records it with [started]. */
        void export(String id) throws Refused;
    }

    /** An export that could not start, and why. */
    static final class Refused extends Exception {
        final String code;

        Refused(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static Viewer viewer;
    private static final Map<String, JSONObject> requests = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) { return size() > KEPT; }
    };

    static synchronized void attach(Viewer open) { viewer = open; }

    static synchronized void detach(Viewer closed) { if (viewer == closed) viewer = null; }

    static String viewerState() {
        Viewer open = open();
        return open == null ? CLOSED : open.state();
    }

    /** Starts an export in the open, ready viewer; the request as [status] reports it. */
    static JSONObject start() throws Refused {
        Viewer open = open();
        String state = open == null ? CLOSED : open.state();
        switch (state) {
            case READY -> { }
            case LOADING -> throw new Refused("VIEWER_LOADING", "The viewer is still loading the model; try again shortly");
            case UNAVAILABLE -> throw new Refused("MODEL_UNAVAILABLE", "The viewer could not show the model");
            default -> throw new Refused("VIEWER_REQUIRED", "Open the viewer first");
        }
        String id = UUID.randomUUID().toString();
        open.export(id);
        return status(id);
    }

    /** Records request [id] as running with the settings and file name it is cut from, unless it already settled. */
    static synchronized void started(String id, JSONObject settings, String name) {
        if (requests.containsKey(id)) return;
        requests.put(id, json("requestId", id, "state", "running", "settings", settings, "name", name));
    }

    /** The viewer's export worker settles request [id] with the pipeline's result; this is final. */
    static synchronized void settled(String id, JSONObject result) {
        JSONObject request = json("requestId", id, "settings", result.opt("settings"), "name", result.opt("name"));
        try {
            if (result.optBoolean("ok")) {
                request.put("state", "saved").put("uri", result.getString("uri"));
            } else {
                String error = result.optString("error");
                request.put("state", "failed").put("code", switch (error) {
                    case "closed" -> "VIEWER_CLOSED";
                    case "too_large" -> "TOO_LARGE";
                    case "incomplete" -> "INCOMPLETE";
                    case "build" -> "BUILD_FAILED";
                    default -> "SAVE_FAILED";
                });
                if (result.has("message")) request.put("message", result.getString("message"));
                if ("too_large".equals(error)) request.put("limit", StlSaver.MAX_TRIANGLES);
            }
        } catch (JSONException e) { throw new IllegalStateException(e); }
        requests.put(id, request);
    }

    static synchronized JSONObject status(String id) {
        return requests.get(id);
    }

    private static synchronized Viewer open() { return viewer; }

    private static JSONObject json(Object... fields) {
        try {
            JSONObject object = new JSONObject();
            for (int i = 0; i < fields.length; i += 2) object.put((String) fields[i], fields[i + 1]);
            return object;
        } catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private AgentExports() {}
}
