package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Thin adapter to the weather widget's authoritative cache and Open-Meteo operations. */
final class WeatherBridge {
    private static final Map<String, String> METHODS = Map.of("get", "get", "refresh", "refresh",
            "search_cities", "cities/search", "set_location", "location/set");
    record Approval(JSONObject arguments, JSONArray details) {}

    // Search is an outbound disclosure, and setting a location also schedules a network refresh.
    static boolean observation(JSONObject args) { return args != null && "get".equals(args.opt("action")); }

    static String approvalReason(JSONObject args) {
        return switch (args == null ? "" : args.optString("action")) {
            case "search_cities" -> "Send this exact city query to Open-Meteo?";
            case "set_location" -> "Change the weather location and fetch its weather from Open-Meteo?";
            default -> "Fetch updated weather for the configured location from Open-Meteo?";
        };
    }

    private static JSONObject payload(JSONObject input) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !METHODS.containsKey(action))
            throw new IOException("WEATHER_ACTION_UNSUPPORTED");
        Set<String> fields = switch (action) {
            case "search_cities" -> Set.of("query");
            case "set_location" -> Set.of("city", "latitude", "longitude");
            default -> Set.of();
        };
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!key.equals("action") && !fields.contains(key)) throw new IOException("INVALID_ARGUMENT");
        }
        JSONObject args = new JSONObject().put("action", action);
        if (action.equals("search_cities")) {
            String query = text(input.opt("query"), "INVALID_QUERY");
            if (query.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
                throw new IOException("INVALID_QUERY");
            args.put("query", query);
        } else if (action.equals("set_location")) {
            args.put("city", text(input.opt("city"), "INVALID_CITY"))
                    .put("latitude", coordinate(input.opt("latitude"), 90, "INVALID_LATITUDE"))
                    .put("longitude", coordinate(input.opt("longitude"), 180, "INVALID_LONGITUDE"));
        }
        return args;
    }

    private static String text(Object value, String code) throws IOException {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 120) throw new IOException(code);
        return text;
    }

    private static double coordinate(Object value, double bound, String code) throws IOException {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()) || Math.abs(number.doubleValue()) > bound)
            throw new IOException(code);
        return number.doubleValue();
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }

    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input);
        JSONArray details = new JSONArray();
        switch (args.getString("action")) {
            case "search_cities" -> details.put("Query Open-Meteo externally; the full query leaves this device.")
                    .put("Full query: " + display(args.getString("query")));
            case "refresh" -> {
                JSONObject current = callProvider("get", new JSONObject());
                details.put("Configured city: " + display(current.getString("city")))
                        .put("Coordinates: " + current.getDouble("latitude") + ", " + current.getDouble("longitude"))
                        .put("Fetch updated weather from Open-Meteo externally using these coordinates; refresh requests are coalesced.");
            }
            case "set_location" -> {
                String previous;
                try { previous = display(callProvider("get", new JSONObject()).getString("city")); }
                catch (IOException | org.json.JSONException unavailable) { previous = "unavailable (current location could not be read)"; }
                details.put("Weather city: " + previous + " -> " + display(args.getString("city")))
                        .put("Requested coordinates: " + args.getDouble("latitude") + ", " + args.getDouble("longitude"))
                        .put("Save this location, clear the previous weather cache and fetch weather from Open-Meteo externally using the requested coordinates.");
            }
            default -> throw new IOException("WEATHER_ACTION_UNSUPPORTED");
        }
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS)
            throw new IOException("TOO_LARGE_TO_CONFIRM");
        return new Approval(args, details);
    }

    private static String display(String value) {
        String quoted = JSONObject.quote(value);
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < quoted.length(); i++) {
            char c = quoted.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR)
                result.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else result.append(c);
        }
        return result.toString();
    }

    static JSONObject control(JSONObject input) throws Exception {
        JSONObject args = payload(input);
        String method = METHODS.get(args.getString("action"));
        args.remove("action");
        return callProvider(method, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.taku.weather.data", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("WEATHER_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) {
            String code = envelope.optString("code", ""), error = envelope.optString("error", "");
            if (!code.isBlank() && !error.isBlank() && !error.equals(code) && !error.startsWith(code + ":")) error = code + ": " + error;
            throw new IOException(!error.isBlank() ? error : !code.isBlank() ? code : "WEATHER_PROVIDER_ERROR");
        }
        JSONObject result = envelope.optJSONObject("result");
        if (result == null) throw new IOException("WEATHER_PROVIDER_ERROR");
        return result;
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", new JSONObject().put("type", "string")
                .put("enum", new JSONArray(new String[]{"get", "refresh", "search_cities", "set_location"})))
                .put("query", PhoneNativeTools.string(120).put("minLength", 1))
                .put("city", PhoneNativeTools.string(120).put("minLength", 1))
                .put("latitude", new JSONObject().put("type", "number").put("minimum", -90).put("maximum", 90))
                .put("longitude", new JSONObject().put("type", "number").put("minimum", -180).put("maximum", 180));
        return new JSONObject().put("type", "function").put("name", "weather")
                .put("description", "Read and configure Taku Weather's shared widget cache through its existing provider. get is a purely local read: city, latitude, longitude, available, stale, fetchedAt, source, error, fetching, refreshScheduled, refreshRetryAfterMs, searchRetryAfterMs, and current when available (temperature_2m, relative_humidity_2m, apparent_temperature, precipitation, weather_code, wind_speed_10m, timezone). refresh coalesces an asynchronous Open-Meteo fetch; poll get for completion, never invent missing weather. search_cities requires a nonblank query <=120 characters without control/bidi characters and sends that exact query to Open-Meteo; returns cities. set_location requires a nonblank city <=120 characters and finite numeric latitude -90..90, longitude -180..180; saves the location, clears old weather and triggers a refresh. The existing provider further limits queries to 2..100 characters and trimmed city names to <=100; its INVALID_ARGUMENT and RATE_LIMITED errors are preserved. Only get is allowed read-only. refresh/search_cities/set_location contact Open-Meteo and need native approval in ask mode; full mode permits them. Approval shows the full query or configured/requested city and coordinates. Do not call confirm_action separately. No Pixel Weather private data is exposed.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private WeatherBridge() {}
}
