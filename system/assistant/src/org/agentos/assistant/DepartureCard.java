package org.agentos.assistant;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/** Host-testable Feed contract and exact-destination deep links. Opening Uber never confirms a ride. */
final class DepartureCard {
    static String id(long eventId) { return "travel.departure." + eventId; }
    static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20"); }
    static String maps(JSONObject route) throws Exception {
        return "https://www.google.com/maps/dir/?api=1&destination=" + route.getDouble("latitude") + "," + route.getDouble("longitude") + "&travelmode=driving";
    }
    static String uber(JSONObject route) throws Exception {
        return "uber://?action=setPickup&pickup=my_location&dropoff[latitude]=" + route.getDouble("latitude")
                + "&dropoff[longitude]=" + route.getDouble("longitude") + "&dropoff[nickname]=" + encode(route.getString("destination"))
                + "&dropoff[formatted_address]=" + encode(route.getString("resolvedAddress"));
    }
    static JSONObject build(JSONObject state) throws Exception {
        JSONObject event = state.getJSONObject("event"), route = state.getJSONObject("route");
        long eventId = event.getLong("eventId");
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(state.getLong("leaveAt")));
        String detail = (long) Math.ceil(route.getLong("durationMs") / 60000.0) + " min drive · Leave at " + time;
        JSONObject elements = new JSONObject();
        elements.put("root", node("Column", new JSONObject().put("gap", 10), "header", "title", "destination", "time", "source", "maps", "uber", "dismiss"));
        elements.put("header", node("AppHeader", new JSONObject().put("title", "Time to leave").put("trailing", "Calendar")));
        elements.put("title", text(event.getString("title"), "body-xl-medium"));
        elements.put("destination", text(event.getString("location"), "body-lg"));
        elements.put("time", text(detail, "body-lg-medium"));
        elements.put("source", text(route.getString("source"), "body-sm"));
        JSONObject actions = new JSONObject();
        action(elements, actions, "maps", "Open route in Google Maps", new JSONObject().put("type", "open-app").put("package", "com.google.android.apps.maps").put("uri", maps(route)));
        action(elements, actions, "uber", "Open Uber ride", new JSONObject().put("type", "open-app").put("package", "com.ubercab").put("uri", uber(route)));
        action(elements, actions, "dismiss", "Dismiss", new JSONObject().put("type", "dismiss"));
        return new JSONObject().put("schema", "taku.feed-card/1").put("id", id(eventId))
                .put("source", new JSONObject().put("id", "agent").put("app", "Calendar departure").put("package", "com.google.android.calendar"))
                .put("layout", new JSONObject().put("span", "full").put("surface", "card"))
                .put("rank", 999999).put("createdAt", state.getLong("createdAt")).put("expiresAt", event.getLong("start"))
                .put("pin", new JSONObject().put("label", "Time to leave").put("icon", new JSONObject()
                        .put("kind", "image").put("src", "asset:feed/icons/check.svg")))
                .put("summary", event.getString("title") + " · " + detail).put("actions", actions)
                .put("ui", new JSONObject().put("catalog", "taku-feed-1").put("spec", new JSONObject().put("root", "root").put("elements", elements)));
    }
    private static JSONObject node(String type, JSONObject props, String... children) throws Exception {
        return new JSONObject().put("type", type).put("props", props).put("children", new JSONArray(Arrays.asList(children)));
    }
    private static JSONObject text(String text, String variant) throws Exception { return node("Text", new JSONObject().put("text", text).put("variant", variant).put("tone", "primary")); }
    private static void action(JSONObject nodes, JSONObject actions, String id, String label, JSONObject intent) throws Exception {
        nodes.put(id, node("Button", new JSONObject().put("label", label).put("variant", id.equals("maps") ? "primary" : "secondary").put("size", "lg"))
                .put("on", new JSONObject().put("press", new JSONObject().put("action", "dispatch").put("params", new JSONObject().put("actionId", id)))));
        actions.put(id, new JSONObject().put("label", label).put("intent", intent));
    }
}
