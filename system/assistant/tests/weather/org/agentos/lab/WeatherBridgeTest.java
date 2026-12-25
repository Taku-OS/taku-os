package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class WeatherBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject args(String action) { return new JSONObject().put("action", action); }
    private static JSONObject location() { return args("set_location").put("city", "上海").put("latitude", 31.23).put("longitude", 121.47); }
    private static JSONObject state() {
        return new JSONObject().put("city", "Guangzhou").put("latitude", 23.1291).put("longitude", 113.2644).put("locationVersion", 3L)
                .put("available", true).put("stale", true).put("fetchedAt", 123456).put("source", "Open-Meteo")
                .put("fetching", false).put("refreshScheduled", true).put("refreshRetryAfterMs", 15000).put("searchRetryAfterMs", 1000)
                .put("error", "HTTP_503").put("current", new JSONObject().put("temperature_2m", 24.5)
                        .put("relative_humidity_2m", 60).put("apparent_temperature", 26).put("precipitation", 0)
                        .put("weather_code", 1).put("wind_speed_10m", 8).put("timezone", "Asia/Shanghai"));
    }
    private static void response(JSONObject result) { MemoryBridge.result = new JSONObject().put("ok", true).put("result", result); }
    private static void command(String method, JSONObject payload) {
        check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user",
                Integer.toString(PhoneAppCatalog.user), "--uri", "content://org.taku.weather.data", "--method", method, "--arg"}),
                "Existing provider, current Android user and method");
        check(new JSONObject(MemoryBridge.command[9]).similar(payload), "Exact provider arguments: " + MemoryBridge.command[9]);
    }
    public static void main(String[] ignored) throws Exception {
        for (String action : new String[]{"get", "refresh", "search_cities", "set_location", "cities/search", "open", "unknown", ""})
            check(WeatherBridge.observation(args(action)) == action.equals("get"), "Only get is local: " + action);
        check(!WeatherBridge.observation(null), "Missing arguments fail closed");
        for (String alias : new String[]{"weather", "taku_phone.weather", "taku_phone/weather", "taku_phone__weather"})
            check(OffDevicePolicy.contained(alias), "Contained alias " + alias);
        check(!OffDevicePolicy.contained("weather_fake"), "No prefix trust");
        JSONObject schema = WeatherBridge.definition().getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(!schema.getBoolean("additionalProperties") && schema.getJSONArray("required").toString().equals("[\"action\"]"), "Strict schema");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 4 && fields.length() == 5, "Only the four requested actions");
        // P2 #8: Schema bounds aligned with WeatherData provider limits (query 2..100, city 1..100).
        check(fields.getJSONObject("query").getInt("minLength") == 2 && fields.getJSONObject("query").getInt("maxLength") == 100
                && fields.getJSONObject("city").getInt("minLength") == 1 && fields.getJSONObject("city").getInt("maxLength") == 100,
                "Text bounds aligned with provider");
        check(fields.getJSONObject("latitude").getInt("minimum") == -90 && fields.getJSONObject("longitude").getInt("maximum") == 180, "Coordinate bounds");

        response(state());
        for (String action : new String[]{"get", "refresh"}) {
            JSONObject input = args(action);
            check(WeatherBridge.control(input).similar(state()), "Preserve all cache fields including nested current and network error");
            command(action, new JSONObject());
            check(input.has("action"), "Do not mutate caller");
        }
        response(new JSONObject().put("available", false).put("stale", true).put("fetchedAt", 0));
        JSONObject unavailable = WeatherBridge.control(args("get"));
        check(!unavailable.getBoolean("available") && !unavailable.has("current"), "No fabricated weather on cache miss");
        String query = "  São Paulo 上海 😀  ";
        JSONObject search = args("search_cities").put("query", query);
        response(new JSONObject().put("cities", new JSONArray().put(new JSONObject().put("name", "São Paulo").put("latitude", -23.55))));
        check(WeatherBridge.control(search).getJSONArray("cities").length() == 1, "Preserve city search shape");
        command("cities/search", new JSONObject().put("query", query));
        response(state());
        WeatherBridge.control(location());
        command("location/set", new JSONObject().put("city", "上海").put("latitude", 31.23).put("longitude", 121.47));
        WeatherBridge.control(location().put("latitude", -90).put("longitude", 180));
        command("location/set", new JSONObject().put("city", "上海").put("latitude", -90).put("longitude", 180));

        MemoryBridge.command = null;
        var approval = WeatherBridge.prepareApproval(search);
        check(MemoryBridge.command == null, "Search approval never calls the provider/network");
        check(approval.details().getString(1).equals("Full query: " + JSONObject.quote(query)), "Show full exact query, including whitespace and Unicode");
        check(approval.details().toString().contains("Open-Meteo") && approval.details().toString().contains("externally"), "Name external destination");
        search.put("query", "changed");
        WeatherBridge.control(approval.arguments());
        command("cities/search", new JSONObject().put("query", query));
        String longest = "x".repeat(100);
        check(WeatherBridge.approvalDetails(args("search_cities").put("query", longest)).getString(1).contains(longest), "No truncation at aligned 100-char limit");
        JSONObject proposed = location();
        approval = WeatherBridge.prepareApproval(proposed);
        command("get", new JSONObject());
        String details = approval.details().toString();
        for (String expected : new String[]{"Guangzhou", "上海", "31.23", "121.47", "Open-Meteo", "clear"})
            check(details.contains(expected), "Location disclosure: " + expected);
        proposed.put("city", "changed").put("latitude", 0);
        WeatherBridge.control(approval.arguments());
        command("location/set", new JSONObject().put("city", "上海").put("latitude", 31.23).put("longitude", 121.47));

        // P1 #6: Refresh approval snapshots city, coordinates, locationVersion, and Android user.
        var refreshApproval = WeatherBridge.prepareApproval(args("refresh"));
        command("get", new JSONObject());
        details = refreshApproval.details().toString();
        check(details.contains("Guangzhou") && details.contains("23.1291") && details.contains("113.2644")
                && details.contains("version 3") && details.contains("user 10")
                && details.contains("Open-Meteo") && details.contains("externally"), "Refresh disclosure includes snapshot version and user");
        WeatherBridge.control(refreshApproval.arguments());
        command("refresh", new JSONObject().put("expectedCity", "Guangzhou").put("expectedLatitude", 23.1291)
                .put("expectedLongitude", 113.2644).put("expectedLocationVersion", 3L));
        // Switching Android user before refresh executes fails closed before contacting provider.
        MemoryBridge.command = null;
        PhoneAppCatalog.user = 11;
        try {
            fails("WEATHER_LOCATION_CHANGED: active Android user changed after approval",
                    () -> WeatherBridge.control(refreshApproval.arguments()));
            check(MemoryBridge.command == null, "User mismatch stops before provider call");
        } finally { PhoneAppCatalog.user = 10; }
        // Model cannot inject snapshot fields into prepareApproval.
        fails("INVALID_ARGUMENT", () -> WeatherBridge.prepareApproval(args("refresh").put("expectedLocationVersion", 0)));

        check(WeatherBridge.approvalDetails(location().put("city", "bad\u202e\ncity")).toString().contains("\\\\u202e"), "Escape city formatting controls");
        check(!WeatherBridge.approvalDetails(location().put("city", "bad\u2028city")).getString(0).contains("\u2028"), "City separators cannot reshape approval");
        MemoryBridge.result = null;
        check(WeatherBridge.approvalDetails(location()).toString().contains("current location could not be read"), "Set works when previous city unavailable");
        fails("WEATHER_SOURCE_UNAVAILABLE", () -> WeatherBridge.prepareApproval(args("refresh")));
        response(state().put("city", "x".repeat(2100)));
        fails("TOO_LARGE_TO_CONFIRM", () -> WeatherBridge.prepareApproval(args("refresh")));

        MemoryBridge.command = null;
        fails("WEATHER_ACTION_UNSUPPORTED", () -> WeatherBridge.control(null));
        fails("WEATHER_ACTION_UNSUPPORTED", () -> WeatherBridge.control(args("open")));
        fails("WEATHER_ACTION_UNSUPPORTED", () -> WeatherBridge.prepareApproval(args("get")));
        fails("INVALID_ARGUMENT", () -> WeatherBridge.control(args("get").put("query", "leak")));
        fails("INVALID_ARGUMENT", () -> WeatherBridge.control(location().put("approved", true)));
        // P2 #8: Pre-validation rejects 1-char queries and >100-char queries/cities BEFORE approval or provider.
        for (Object invalid : new Object[]{JSONObject.NULL, 1, true, "", "  ", "\u2003", "a", " a ", "x".repeat(101)}) {
            fails("INVALID_QUERY", () -> WeatherBridge.control(args("search_cities").put("query", invalid)));
            fails("INVALID_QUERY", () -> WeatherBridge.prepareApproval(args("search_cities").put("query", invalid)));
        }
        for (Object invalid : new Object[]{JSONObject.NULL, 1, true, "", "  ", "x".repeat(101)}) {
            fails("INVALID_CITY", () -> WeatherBridge.control(location().put("city", invalid)));
            fails("INVALID_CITY", () -> WeatherBridge.prepareApproval(location().put("city", invalid)));
        }
        for (String invalid : new String[]{"a\nb", "a\tb", "a\u0000b", "a\u007fb", "a\u0085b", "a\u202eb", "a\u2028b"})
            fails("INVALID_QUERY", () -> WeatherBridge.prepareApproval(args("search_cities").put("query", invalid)));
        fails("INVALID_QUERY", () -> WeatherBridge.control(args("search_cities")));
        for (Object invalid : new Object[]{JSONObject.NULL, "23.1", true, -90.001, 90.001})
            fails("INVALID_LATITUDE", () -> WeatherBridge.control(location().put("latitude", invalid)));
        for (Object invalid : new Object[]{JSONObject.NULL, "113.2", true, -180.001, 180.001})
            fails("INVALID_LONGITUDE", () -> WeatherBridge.control(location().put("longitude", invalid)));
        for (String field : new String[]{"latitude", "longitude"}) {
            for (double invalid : new double[]{Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
                JSONObject input = new JSONObject() {
                    @Override public Object opt(String key) { return key.equals(field) ? invalid : super.opt(key); }
                };
                input.put("action", "set_location").put("city", "上海").put("latitude", 0).put("longitude", 0);
                fails("INVALID_" + field.toUpperCase(java.util.Locale.ROOT), () -> WeatherBridge.control(input));
            }
        }
        check(MemoryBridge.command == null, "Invalid arguments never reach provider");
        for (String error : new String[]{"RATE_LIMITED: wait before searching again; see get.searchRetryAfterMs",
                "WEATHER_LOCATION_CHANGED: saved weather location changed after approval",
                "INVALID_ARGUMENT: city query needs 2–100 characters", "STATE_WRITE_FAILED", "HTTP_503"}) {
            MemoryBridge.result = new JSONObject().put("ok", false).put("error", error);
            fails(error, () -> WeatherBridge.control(args("search_cities").put("query", "x".repeat(100))));
        }
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "PERMISSION_DENIED");
        fails("PERMISSION_DENIED", () -> WeatherBridge.control(args("get")));
        MemoryBridge.result.put("error", "Access refused");
        fails("PERMISSION_DENIED: Access refused", () -> WeatherBridge.control(args("get")));
        MemoryBridge.result.put("error", "PERMISSION_DENIED: Access refused");
        fails("PERMISSION_DENIED: Access refused", () -> WeatherBridge.control(args("get")));
        MemoryBridge.result = new JSONObject().put("ok", false);
        fails("WEATHER_PROVIDER_ERROR", () -> WeatherBridge.control(args("get")));
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", "bad result");
        fails("WEATHER_PROVIDER_ERROR", () -> WeatherBridge.control(args("get")));
        MemoryBridge.result = null;
        fails("WEATHER_SOURCE_UNAVAILABLE", () -> WeatherBridge.control(args("get")));
        System.out.println("WeatherBridgeTest: " + checks + " checks passed (host only; no network or device actions)");
    }
}

final class MemoryBridge {
    static String[] command;
    static JSONObject result;
    static String command(String... args) { command = args; return "unused"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog {
    static int user = 10;
    static int currentUser() { return user; }
}
final class PhoneNativeTools {
    static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); }
}
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}
