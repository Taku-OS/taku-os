package org.agentos.lab;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Both Agent and CLI read the same current-user activity provider. */
final class ActivityHistoryBridge {
    private static final String URI = "content://org.agentos.assistant.activity-history";

    private static JSONObject window() throws Exception {
        return new JSONObject()
                .put("from", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("to", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("packageName", PhoneNativeTools.string(120))
                .put("limit", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 50))
                .put("offset", new JSONObject().put("type", "integer").put("minimum", 0));
    }

    static JSONObject usageDefinition() throws Exception {
        return PhoneNativeTools.tool("app_usage",
                "Read foreground activity in [from,to), epoch ms, up to 31 days ending no later than now. "
                + "Omit action for the existing single-app totals (packageName required). "
                + "Use action=sessions for individual time intervals, newest first, across allowed apps or one packageName. "
                + "Follow nextOffset for more. Activity may include agent/virtual displays. Missing events can undercount. "
                + "Zero never proves no use. For daily reminder progress use content_wellbeing with evaluate.",
                window().put("action", new JSONObject().put("type", "string")
                        .put("enum", new JSONArray().put("summary").put("sessions"))), "from", "to");
    }

    static JSONObject usage(JSONObject args) throws Exception {
        if (!args.has("action") || "summary".equals(args.opt("action"))) return AppUsageReader.read(args);
        if (!"sessions".equals(args.opt("action"))) throw new IllegalArgumentException("INVALID_USAGE_ACTION");
        JSONObject input = new JSONObject(args.toString());
        input.remove("action");
        return query("sessions", input);
    }

    private static JSONObject query(String method, JSONObject input) throws Exception {
        int user = PhoneAppCatalog.currentUser();
        JSONObject page = NativeProviderCall.call(URI, method, input, "ACTIVITY_SOURCE_UNAVAILABLE", "ACTIVITY_QUERY_FAILED");
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        return page;
    }

    private ActivityHistoryBridge() {}
}
