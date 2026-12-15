package org.agentos.lab;

import org.json.*;

/** Public taku_phone.food_delivery schema; approval is runtime-owned, never a tool argument. */
final class FoodDeliveryBridge {
    static JSONObject definition() throws Exception {
        JSONObject props = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{
                    "prepare_search", "open_search"})))
                .put("platform", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"doordash", "ubereats"})));
        props.put("query", string(200));
        return new JSONObject().put("type", "function").put("name", "food_delivery")
                .put("description", "DoorDash / Uber Eats search. Load taku-doordash or taku-uber-eats. prepare_search returns a package-pinned search plan. open_search dispatches it on the main screen and may fall back to the app home. Neither action adds items, submits orders or pays.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", props)
                    .put("required", new JSONArray(new String[]{"action", "platform", "query"})).put("additionalProperties", false));
    }
    private static JSONObject string(int max) throws Exception { return new JSONObject().put("type", "string").put("maxLength", max); }
}
