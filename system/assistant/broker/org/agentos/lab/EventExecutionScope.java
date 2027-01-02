package org.agentos.lab;

import java.util.Iterator;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * What a scheduled task may do beyond a read-only turn, as the user approved it: a fixed list of
 * capabilities, and the exact apps it may open in its background workspace.
 *
 * <p>This is a whitelist of calls, never a permission mode. Taps, text input, links, purchases,
 * messages and commands have no capability here, so no scope can express them.
 */
final class EventExecutionScope {
    /** Open the listed apps on a background screen and look at them. */
    static final String BACKGROUND_APPS = "background_apps";
    /** Look up something online that costs nothing. A lookup that uses credits is never in a scope: no schedule spends unattended. */
    static final String WEB_LOOKUP = "web_lookup";
    static final Set<String> CAPABILITIES = Set.of(BACKGROUND_APPS, WEB_LOOKUP);
    static final int MAX_PACKAGES = 4;
    private static final Set<String> WEATHER_QUERIES = Set.of("refresh", "search_cities");

    private EventExecutionScope() {}

    /** The canonical scope of {@code raw}; a missing one is the empty scope, a read-only turn. */
    static JSONObject parse(Object raw) throws Exception {
        if (raw == null || raw == JSONObject.NULL) return canonical(Set.of(), Set.of());
        if (!(raw instanceof JSONObject spec)) throw invalid();
        for (Iterator<String> keys = spec.keys(); keys.hasNext(); )
            if (!Set.of("capabilities", "packages").contains(keys.next())) throw invalid();
        Set<String> capabilities = strings(spec.opt("capabilities")), packages = strings(spec.opt("packages"));
        if (!CAPABILITIES.containsAll(capabilities) || packages.size() > MAX_PACKAGES) throw invalid();
        for (String name : packages) if (name.length() > 255 || !name.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) throw invalid();
        if (capabilities.contains(BACKGROUND_APPS) == packages.isEmpty()) throw invalid();
        return canonical(capabilities, packages);
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("EVENT_EXECUTION_SCOPE_INVALID"); }

    private static JSONObject canonical(Set<String> capabilities, Set<String> packages) throws Exception {
        return new JSONObject().put("capabilities", new JSONArray(capabilities)).put("packages", new JSONArray(packages));
    }

    private static TreeSet<String> strings(Object raw) throws Exception {
        TreeSet<String> values = new TreeSet<>();
        if (raw == null) return values;
        if (!(raw instanceof JSONArray array)) throw invalid();
        for (int i = 0; i < array.length(); i++) {
            if (!(array.get(i) instanceof String value)) throw invalid();
            values.add(value);
        }
        return values;
    }

    static boolean isEmpty(JSONObject scope) { return scope == null || scope.optJSONArray("capabilities").length() == 0; }

    /** Whether everything {@code other} names is named by {@code scope} too. */
    static boolean covers(JSONObject scope, JSONObject other) throws Exception {
        if (isEmpty(other)) return true;
        return !isEmpty(scope) && strings(scope.getJSONArray("capabilities")).containsAll(strings(other.getJSONArray("capabilities")))
                && strings(scope.getJSONArray("packages")).containsAll(strings(other.getJSONArray("packages")));
    }

    /** Whether {@code scope} covers exactly this call. */
    static boolean permits(JSONObject scope, String tool, JSONObject arguments) throws Exception {
        if (isEmpty(scope) || arguments == null) return false;
        Set<String> capabilities = strings(scope.getJSONArray("capabilities"));
        if (tool.equals("weather")) return capabilities.contains(WEB_LOOKUP) && WEATHER_QUERIES.contains(arguments.optString("action"));
        if (!capabilities.contains(BACKGROUND_APPS)) return false;
        Set<String> packages = strings(scope.getJSONArray("packages"));
        return switch (tool) {
            case "request_apps", "release_apps" -> arguments.opt("packages") instanceof JSONArray requested && requested.length() > 0
                    && packages.containsAll(strings(requested));
            case "open_app" -> packages.contains(arguments.optString("packageName"));
            default -> false;
        };
    }
}
