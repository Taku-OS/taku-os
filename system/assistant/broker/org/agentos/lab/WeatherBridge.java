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
    private static final Set<String> REFRESH_SNAPSHOT_FIELDS = Set.of(
            "expectedCity", "expectedLatitude", "expectedLongitude", "expectedLocationVersion", "expectedUser");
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

    private static JSONObject payload(JSONObject input, boolean allowRefreshSnapshot) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !METHODS.containsKey(action))
            throw new IOException("WEATHER_ACTION_UNSUPPORTED");
        Set<String> fields = switch (action) {
            case "search_cities" -> Set.of("query");
            case "set_location" -> Set.of("city", "latitude", "longitude");
            case "refresh" -> allowRefreshSnapshot ? REFRESH_SNAPSHOT_FIELDS : Set.of();
            default -> Set.of();
        };
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!key.equals("action") && !fields.contains(key)) throw new IOException("INVALID_ARGUMENT");
        }
        JSONObject args = new JSONObject().put("action", action);
        if (action.equals("search_cities")) {
            String query = queryText(input.opt("query"));
            args.put("query", query);
        } else if (action.equals("set_location")) {
            args.put("city", cityText(input.opt("city")))
                    .put("latitude", coordinate(input.opt("latitude"), 90, "INVALID_LATITUDE"))
                    .put("longitude", coordinate(input.opt("longitude"), 180, "INVALID_LONGITUDE"));
        } else if (action.equals("refresh") && allowRefreshSnapshot && hasAnySnapshotField(input)) {
            if (!(input.opt("expectedCity") instanceof String city) || city.isBlank() || city.length() > 100)
                throw new IOException("INVALID_ARGUMENT");
            double lat = coordinate(input.opt("expectedLatitude"), 90, "INVALID_ARGUMENT");
            double lon = coordinate(input.opt("expectedLongitude"), 180, "INVALID_ARGUMENT");
            Object version = input.opt("expectedLocationVersion");
            if (!(version instanceof Integer || version instanceof Long) || ((Number) version).longValue() < 0)
                throw new IOException("INVALID_ARGUMENT");
            Object user = input.opt("expectedUser");
            if (!(user instanceof Integer || user instanceof Long) || ((Number) user).longValue() < 0
                    || ((Number) user).longValue() > Integer.MAX_VALUE)
                throw new IOException("INVALID_ARGUMENT");
            args.put("expectedCity", city).put("expectedLatitude", lat).put("expectedLongitude", lon)
                    .put("expectedLocationVersion", ((Number) version).longValue())
                    .put("expectedUser", ((Number) user).intValue());
        }
        return args;
    }

    private static boolean hasAnySnapshotField(JSONObject input) {
        for (String field : REFRESH_SNAPSHOT_FIELDS) if (input.has(field)) return true;
        return false;
    }

    /** Matches WeatherData.search: 2..100 characters (trimmed length >= 2, total length <= 100), no control/bidi chars. */
    private static String queryText(Object value) throws IOException {
        if (!(value instanceof String text) || text.length() > 100 || text.trim().length() < 2)
            throw new IOException("INVALID_QUERY");
        if (text.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw new IOException("INVALID_QUERY");
        return text;
    }

    /** Matches WeatherData.location: nonblank trimmed city name of 1..100 characters. */
    private static String cityText(Object value) throws IOException {
        if (!(value instanceof String text)) throw new IOException("INVALID_CITY");
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.length() > 100 || text.length() > 100)
            throw new IOException("INVALID_CITY");
        return text;
    }

    private static double coordinate(Object value, double bound, String code) throws IOException {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()) || Math.abs(number.doubleValue()) > bound)
            throw new IOException(code);
        return number.doubleValue();
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }

    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input, false);
        JSONArray details = new JSONArray();
        switch (args.getString("action")) {
            case "search_cities" -> details.put("Query Open-Meteo externally; the full query leaves this device.")
                    .put("Full query: " + display(args.getString("query")));
            case "refresh" -> {
                int user = PhoneAppCatalog.currentUser();
                JSONObject current = invoke(user, "get", new JSONObject());
                String city = current.getString("city");
                double lat = coordinate(current.opt("latitude"), 90, "WEATHER_PROVIDER_ERROR");
                double lon = coordinate(current.opt("longitude"), 180, "WEATHER_PROVIDER_ERROR");
                long version = current.has("locationVersion") ? current.getLong("locationVersion") : 0L;
                if (version < 0) throw new IOException("WEATHER_PROVIDER_ERROR");
                args.put("expectedCity", city).put("expectedLatitude", lat).put("expectedLongitude", lon)
                        .put("expectedLocationVersion", version).put("expectedUser", user);
                details.put("Configured city: " + display(city))
                        .put("Coordinates: " + lat + ", " + lon + " (version " + version + ", user " + user + ")")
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
        JSONObject args = payload(input, true);
        String action = args.getString("action");
        String method = METHODS.get(action);
        args.remove("action");
        if (action.equals("refresh") && args.has("expectedUser")) {
            int expectedUser = args.getInt("expectedUser");
            if (expectedUser != PhoneAppCatalog.currentUser()) {
                throw new IOException("WEATHER_LOCATION_CHANGED: active Android user changed after approval");
            }
            args.remove("expectedUser");
            return invoke(expectedUser, method, args);
        }
        return callProvider(method, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        int user = PhoneAppCatalog.currentUser();
        NativeProviderCall.Provider target = (operation, input) -> invoke(user, operation, input);
        return NativeProviderCall.await(target.call(method, args), target);
    }

    private static JSONObject invoke(int user, String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(user),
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
                .put("query", PhoneNativeTools.string(100).put("minLength", 2))
                .put("city", PhoneNativeTools.string(100).put("minLength", 1))
                .put("latitude", new JSONObject().put("type", "number").put("minimum", -90).put("maximum", 90))
                .put("longitude", new JSONObject().put("type", "number").put("minimum", -180).put("maximum", 180));
        return new JSONObject().put("type", "function").put("name", "weather")
                .put("description", "Read and configure Taku Weather's shared widget cache through its existing provider. get is a purely local read: city, latitude, longitude, locationVersion, available, stale, fetchedAt, source, error, fetching, refreshScheduled, refreshRetryAfterMs, searchRetryAfterMs, and current when available (temperature_2m, relative_humidity_2m, apparent_temperature, precipitation, weather_code, wind_speed_10m, timezone). refresh coalesces an asynchronous Open-Meteo fetch; poll get for completion, never invent missing weather. search_cities requires a query of 2..100 characters (trimmed length >=2) without control/bidi characters and sends that exact query to Open-Meteo; returns cities. set_location requires a nonblank city <=100 characters and finite numeric latitude -90..90, longitude -180..180; saves the location, clears old weather and triggers a refresh. Provider INVALID_ARGUMENT, RATE_LIMITED, and WEATHER_LOCATION_CHANGED errors are preserved. Only get is allowed read-only. refresh/search_cities/set_location contact Open-Meteo and need native approval in ask mode; full mode permits them. Approval shows the full query or configured/requested city, coordinates, and location version; if the saved location or Android user changes before refresh executes, refresh fails with WEATHER_LOCATION_CHANGED. Do not call confirm_action separately. No Pixel Weather private data is exposed.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private WeatherBridge() {}
}
