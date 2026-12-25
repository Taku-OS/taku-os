package org.agentos.assistant;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

public final class SceneRoutes {
    interface Work<T> { T run() throws Exception; }
    /** Nothing here changes the configuration beside a switch. */
    static <T> T inTurn(Work<T> work) throws Exception { return work.run(); }
    public static String get(Context context, String scene) { return "group/current"; }
    public static JSONArray groups(Context context) throws Exception {
        return new JSONArray().put(new JSONObject().put("id", "current"));
    }
}
