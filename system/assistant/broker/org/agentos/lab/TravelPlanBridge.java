package org.agentos.lab;

import java.io.IOException;
import org.json.*;

/** Read-only departure calculation from the caller's event and route observations. */
final class TravelPlanBridge {
    static boolean observation(JSONObject args) { return args != null && "plan".equals(args.optString("action")); }
    static JSONObject control(String thread, JSONObject args) throws Exception {
        String action = args.optString("action");
        if (!action.equals("plan")) throw new IOException("TRAVEL_ACTION_UNSUPPORTED");
        return TravelPlan.calculate(args, System.currentTimeMillis());
    }
    static JSONObject definition() throws Exception {
        JSONObject eventFields = new JSONObject().put("id", PhoneNativeTools.string(128)).put("location", PhoneNativeTools.string(500))
                .put("start", new JSONObject().put("type", "integer"));
        for (String f : new String[]{"allDay", "cancelled", "declined"}) eventFields.put(f, new JSONObject().put("type", "boolean"));
        JSONObject routeFields = new JSONObject();
        for (String f : new String[]{"origin","destination"}) routeFields.put(f, PhoneNativeTools.string(500));
        routeFields.put("source", PhoneNativeTools.string(200));
        routeFields.put("mode", new JSONObject().put("type","string").put("enum",new JSONArray(new String[]{"driving","walking","bicycling","transit","two-wheeler"})));
        for (String f : new String[]{"durationSeconds","trafficDurationSeconds","observedAt"}) routeFields.put(f, new JSONObject().put("type", "integer"));
        JSONObject fields = new JSONObject().put("action", new JSONObject().put("type", "string").put("enum", new JSONArray().put("plan")))
                .put("event", object(eventFields, "id", "location", "start"))
                .put("route", object(routeFields, "origin", "destination", "source", "mode", "durationSeconds", "observedAt"))
                .put("bufferMinutes", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 180));
        return PhoneNativeTools.tool("travel_plan", "Calculate departure from an observed calendar event (id,start epoch ms,exact physical location) and attributed route (origin,destination exactly matching location,mode,durationSeconds,optional trafficDurationSeconds,observedAt epoch ms,source). No network traffic query. Observations older than 5 min/future are refused. Never creates a calendar event or reminder, navigates or books.", fields, "action", "event", "route");
    }
    private static JSONObject object(JSONObject properties, String... required) throws Exception {
        return new JSONObject().put("type","object").put("properties",properties).put("required",new JSONArray(required)).put("additionalProperties",false);
    }
}
