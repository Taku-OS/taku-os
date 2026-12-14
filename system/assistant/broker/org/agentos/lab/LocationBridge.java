package org.agentos.lab;

import java.io.IOException;
import org.json.*;

/** Read the current Android location without opening Maps or registering location watches. */
final class LocationBridge {
    static boolean observation(JSONObject args) {
        return args != null && "current".equals(args.optString("action"));
    }
    static JSONObject control(String thread, JSONObject input) throws Exception {
        if (PhoneAppCatalog.currentUser() != 0) throw new IOException("LOCATION_USER_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String action = args.getString("action"); args.remove("action");
        if (action.equals("current")) {
            TravelPlan.only(args);
            String output = MemoryBridge.command("/system/bin/env", "CLASSPATH=" + System.getProperty("java.class.path"),
                    "/system/bin/app_process", "/system/bin", "org.agentos.lab.PhoneLocationProbe");
            String marker = "TAKU_LOCATION:"; int at = output.indexOf(marker);
            if (at < 0) {
                for (String line : output.split("\n")) if (line.startsWith("TAKU_LOCATION_ERROR:")) throw new IOException(line.substring(20).trim());
                throw new IOException("LOCATION_UNAVAILABLE");
            }
            return new JSONObject(output.substring(at + marker.length()).trim());
        }
        throw new IOException("LOCATION_ACTION_UNSUPPORTED");
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", new JSONObject().put("type", "string").put("enum", new JSONArray().put("current")));
        return PhoneNativeTools.tool("location", "Read the current Android location (<=120 s old) with age, provider, accuracy, cached and mock flags. Request a fresh fix if needed. No location history or settings changes.", fields, "action");
    }
}
