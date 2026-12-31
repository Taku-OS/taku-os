package org.agentos.assistant;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Current-user package filtering and permission preconditions, independent of Android. */
final class AppsLogic {
    static final Set<String> ERRORS = Set.of("APPS_PERMISSION_DENIED", "APPS_PROVIDER_ERROR", "APPS_SOURCE_UNAVAILABLE",
            "APPS_ACTION_UNSUPPORTED", "APPS_CONFIRMATION_REQUIRED", "APP_NOT_FOUND", "APP_DISABLED", "APP_SUSPENDED",
            "APP_NOT_LAUNCHABLE", "APP_NOT_ALLOWED", "APP_CHANGED", "PROTECTED_PACKAGE", "PERMISSION_MODIFICATION_DENIED",
            "PERMISSION_MODIFICATION_UNAVAILABLE", "PERMISSION_UPDATE_NOT_VERIFIED", "PERMISSION_NOT_RUNTIME",
            "PERMISSION_NOT_DECLARED", "PERMISSION_FIXED", "TAKU_ROOT_PROTECTED", "TAKU_PERMISSIONS_UNAVAILABLE",
            "INVALID_APP_PACKAGE", "INVALID_PERMISSION", "INVALID_SCOPE", "INVALID_STATE", "INVALID_TARGET",
            "INVALID_SORT", "INVALID_QUERY", "INVALID_ARGUMENT", "INVALID_LIMIT", "INVALID_OFFSET", "INVALID_JSON",
            "REQUEST_TOO_LARGE", "RESULT_TOO_LARGE_NARROW_QUERY", "ANDROID_USER_CHANGED", "MANUAL_MODE_LOCKED",
            "DENY_MODE_LOCKED", "PERMISSION_DENIED");
    static final Set<String> MUTATIONS = Set.of("set_permission", "revoke_permission");
    static final Set<String> SCOPES = Set.of("memory.read", "memory.write", "taku.control", "taku.agent.invoke");
    static final Map<String, Set<String>> FIELDS = Map.of(
            "list", Set.of("scope", "query", "launchableOnly", "includeDisabled", "sort", "offset", "limit"),
            "details", Set.of("packageName"), "permissions", Set.of("packageName"),
            "launch", Set.of("packageName", "launchActivity", "appIdentity"),
            "resolve_action", Set.of("action", "packageName", "target", "scope", "permission", "state"),
            "set_permission", Set.of("packageName", "target", "scope", "permission", "state", "appIdentity", "confirmation"),
            "revoke_permission", Set.of("packageName", "target", "scope", "permission", "state", "appIdentity", "confirmation"),
            "consume_permission_voucher", Set.of("action", "packageName", "target", "scope", "permission", "state", "appIdentity", "confirmation"));
    record App(String packageName, String appName, String versionName, long versionCode, boolean isSystem,
               boolean isUpdatedSystemApp, boolean enabled, boolean suspended, boolean launchable,
               long firstInstallTimeMs, long lastUpdateTimeMs, int uid) {}
    record Query(String scope, String query, boolean launchableOnly, boolean includeDisabled, String sort, int offset, int limit) {}
    record Page(List<App> apps, int total, Integer nextOffset) {}
    record Change(String packageName, String target, String permission, String scope, String state) {}

    static void fields(String method, Map<String, Object> input) {
        Set<String> allowed = FIELDS.get(method == null ? "" : method);
        if (allowed == null) throw new IllegalArgumentException("APPS_ACTION_UNSUPPORTED");
        for (String key : input.keySet()) if (!allowed.contains(key)) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }
    static String packageName(Object value) {
        if (!(value instanceof String name) || name.length() > 200
                || !name.matches("android|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))
            throw new IllegalArgumentException("INVALID_APP_PACKAGE");
        return name;
    }
    static Query query(Map<String, Object> input) {
        String scope = option(input, "scope", "user", Set.of("user", "system", "all"), "INVALID_SCOPE");
        String sort = option(input, "sort", "name", Set.of("name", "package", "installedAt", "updatedAt"), "INVALID_SORT");
        Object raw = input.getOrDefault("query", "");
        if (!(raw instanceof String query) || query.length() > 200 || query.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("INVALID_QUERY");
        return new Query(scope, query.strip(), flag(input, "launchableOnly", false), flag(input, "includeDisabled", true), sort,
                integer(input.getOrDefault("offset", 0), 0, 4096, "INVALID_OFFSET"),
                integer(input.getOrDefault("limit", 50), 1, 100, "INVALID_LIMIT"));
    }
    static Page list(List<App> apps, Query query) {
        Comparator<App> order = switch (query.sort()) {
            case "package" -> Comparator.comparing(App::packageName);
            case "installedAt" -> Comparator.comparingLong(App::firstInstallTimeMs).reversed();
            case "updatedAt" -> Comparator.comparingLong(App::lastUpdateTimeMs).reversed();
            default -> Comparator.comparing(a -> a.appName().toLowerCase(Locale.ROOT));
        };
        String needle = query.query().toLowerCase(Locale.ROOT);
        List<App> selected = apps.stream().filter(a -> (query.scope().equals("all")
                || query.scope().equals("system") == (a.isSystem() || a.isUpdatedSystemApp()))
                && (!query.launchableOnly() || a.launchable()) && (query.includeDisabled() || a.enabled())
                && (a.appName().toLowerCase(Locale.ROOT).contains(needle) || a.packageName().toLowerCase(Locale.ROOT).contains(needle)))
                .sorted(order.thenComparing(App::packageName)).toList();
        int from = Math.min(query.offset(), selected.size()), end = Math.min(from + query.limit(), selected.size());
        return new Page(List.copyOf(selected.subList(from, end)), selected.size(), end < selected.size() ? end : null);
    }
    static Change change(String action, Map<String, Object> input) {
        String pkg = packageName(input.get("packageName"));
        String target = option(input, "target", "", Set.of("android", "taku"), "INVALID_TARGET");
        String permission = "", scope = "";
        if (target.equals("taku")) {
            if (input.containsKey("permission")) throw new IllegalArgumentException("INVALID_ARGUMENT");
            if ("taku.root".equals(input.get("scope"))) throw new IllegalArgumentException("TAKU_ROOT_PROTECTED");
            scope = option(input, "scope", "", SCOPES, "INVALID_SCOPE");
        } else {
            if (input.containsKey("scope")) throw new IllegalArgumentException("INVALID_ARGUMENT");
            Object raw = input.get("permission");
            if (!(raw instanceof String name) || name.length() > 256 || !name.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))
                throw new IllegalArgumentException("INVALID_PERMISSION");
            permission = name;
        }
        String revoked = target.equals("taku") ? "deny" : "revoke";
        String state = option(input, "state", action.equals("revoke_permission") ? revoked : "",
                target.equals("taku") ? Set.of("allow", "deny", "default") : Set.of("grant", "revoke"), "INVALID_STATE");
        if (action.equals("revoke_permission") && !state.equals(revoked)) throw new IllegalArgumentException("INVALID_STATE");
        return new Change(pkg, target, permission, scope, state);
    }
    static void launchable(App app) {
        if (!app.enabled()) throw new IllegalArgumentException("APP_DISABLED");
        if (app.suspended()) throw new IllegalArgumentException("APP_SUSPENDED");
        if (!app.launchable()) throw new IllegalArgumentException("APP_NOT_LAUNCHABLE");
    }
    static void declared(String[] requested, String permission) {
        if (requested == null || !java.util.Arrays.asList(requested).contains(permission))
            throw new IllegalArgumentException("PERMISSION_NOT_DECLARED");
    }
    static void runtime(boolean dangerous, int targetSdk) {
        if (!dangerous || targetSdk < 23) throw new IllegalArgumentException("PERMISSION_NOT_RUNTIME");
    }
    static void mutable(App app, boolean platformSigned, boolean sharedUid) {
        if (app.packageName().equals("org.agentos.assistant") || app.packageName().equals("android")
                || app.uid() % 100000 < 10000 || platformSigned) throw new IllegalArgumentException("PROTECTED_PACKAGE");
        if (sharedUid) throw new IllegalArgumentException("PERMISSION_MODIFICATION_DENIED");
    }
    static String option(Map<String, Object> args, String key, String fallback, Set<String> choices, String code) {
        Object value = args.getOrDefault(key, fallback);
        if (!(value instanceof String text) || !choices.contains(text)) throw new IllegalArgumentException(code);
        return text;
    }
    private static boolean flag(Map<String, Object> args, String key, boolean fallback) {
        Object value = args.getOrDefault(key, fallback);
        if (!(value instanceof Boolean flag)) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return flag;
    }
    private static int integer(Object value, int min, int max, String code) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < min || ((Number) value).longValue() > max)
            throw new IllegalArgumentException(code);
        return ((Number) value).intValue();
    }
    private AppsLogic() {}
}
