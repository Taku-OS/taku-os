package org.agentos.lab;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

/** Only the search routes for DoorDash and Uber Eats. Neither action mutates a cart. */
final class FoodDeliveryTool {
    private FoodDeliveryTool() {}

    static boolean launchesApp(JSONObject args) { return args != null && "open_search".equals(args.optString("action")); }

    static String packageName(String platform) throws IOException {
        if ("doordash".equals(platform)) return "com.dd.doordash";
        if ("ubereats".equals(platform)) return "com.ubercab.eats";
        throw invalid("PLATFORM");
    }
    static IOException invalid(String detail) { return new IOException("FOOD_DELIVERY_" + detail); }

    static void validate(JSONObject args) throws Exception {
        if (args == null) throw invalid("INVALID_ARGUMENT");
        String action = text(args, "action", 40);
        packageName(text(args, "platform", 20));
        if (!action.equals("prepare_search") && !action.equals("open_search")) throw invalid("ACTION");
        keys(args, Set.of("action", "platform", "query"));
        navigation(args);
    }

    static void gate(JSONObject args, String mode, boolean approved) throws Exception {
        validate(args);
        if (!Set.of("readOnly", "ask", "full").contains(mode)) throw invalid("PERMISSION_MODE");
        if (mode.equals("readOnly")) throw invalid("READ_ONLY");
        if (mode.equals("ask") && !approved)
            throw invalid("CONFIRMATION_REQUIRED");
    }

    static JSONObject execute(JSONObject args, String mode, boolean approved) throws Exception {
        gate(args, mode, approved);
        return navigation(args);
    }

    private static JSONObject navigation(JSONObject args) throws Exception {
        String platform = args.getString("platform"), action = args.getString("action");
        String base = platform.equals("doordash") ? "https://www.doordash.com" : "https://www.ubereats.com";
        String query = URLEncoder.encode(text(args, "query", 200), StandardCharsets.UTF_8.name());
        String url = base + (platform.equals("doordash") ? "/search/store/" + query.replace("+", "%20") + "/" : "/search?q=" + query);
        return new JSONObject().put("platform", platform).put("action", action)
                .put("intent", new JSONObject().put("action", "android.intent.action.VIEW").put("packageName", packageName(platform)).put("url", url))
                .put("launched", false).put("submitted", false).put("autoExecute", false);
    }

    private static String text(JSONObject args, String key, int max) throws Exception {
        Object raw = args.opt(key);
        if (!(raw instanceof String) || ((String)raw).isBlank() || ((String)raw).length() > max
                || ((String)raw).codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            throw invalid("INVALID_" + key.toUpperCase(Locale.ROOT));
        return (String)raw;
    }
    private static void keys(JSONObject args, Set<String> allowed) throws Exception {
        Iterator<String> keys = args.keys();
        while (keys.hasNext()) if (!allowed.contains(keys.next())) throw invalid("UNSUPPORTED_FIELD");
    }
}
