package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Legacy discovery stays separate; explicit actions use the authoritative current-user provider. */
final class AppsBridge {
    private static final Set<String> READS = Set.of("list", "details", "permissions");
    private static final Set<String> PERMISSIONS = Set.of("set_permission", "revoke_permission");
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "list", Set.of("scope", "query", "launchableOnly", "includeDisabled", "sort", "offset", "limit"),
            "details", Set.of("packageName"), "permissions", Set.of("packageName"), "launch", Set.of("packageName"),
            "set_permission", Set.of("packageName", "target", "scope", "permission", "state"),
            "revoke_permission", Set.of("packageName", "target", "scope", "permission", "state"));
    record Approval(JSONObject arguments, JSONArray details) {}
    static boolean observation(JSONObject args) { return args == null || !args.has("action") || READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && PERMISSIONS.contains(args.optString("action")); }
    static boolean requiresVoucher(JSONObject args) { return requiresApproval(args); }
    static String approvalReason(JSONObject args) {
        return args.optString("action").equals("launch") ? "Open this app on the main screen?" : "Change this app's permission?";
    }
    private static JSONObject payload(JSONObject input, boolean frozen) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !FIELDS.containsKey(action)) throw new IOException("APPS_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject args = new JSONObject().put("action", action);
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next(); if (key.equals("action")) continue;
            if (!FIELDS.get(action).contains(key) && !(frozen && !READS.contains(action) && (key.equals("appIdentity")
                    || action.equals("launch") && key.equals("launchActivity")))) throw new IOException("INVALID_ARGUMENT");
            args.put(key, input.get(key));
        }
        if (!action.equals("list")) {
            Object pkg = args.opt("packageName");
            if (!(pkg instanceof String name) || name.length() > 200 || !name.matches("android|[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))
                throw new IOException("INVALID_APP_PACKAGE");
        }
        if (PERMISSIONS.contains(action)) {
            String target = option(args, "target", "", Set.of("android", "taku"), "INVALID_TARGET");
            String revoked = target.equals("taku") ? "deny" : "revoke";
            String state = option(args, "state", action.equals("revoke_permission") ? revoked : "",
                    target.equals("taku") ? Set.of("allow", "deny", "default") : Set.of("grant", "revoke"), "INVALID_STATE");
            if (action.equals("revoke_permission") && !state.equals(revoked)) throw new IOException("INVALID_STATE");
            args.put("state", state);
            if (target.equals("taku")) {
                if (args.has("permission")) throw new IOException("INVALID_ARGUMENT");
                if (args.optString("scope").equals("taku.root")) throw new IOException("TAKU_ROOT_PROTECTED");
                option(args, "scope", "", Set.of("memory.read", "memory.write", "taku.control", "taku.agent.invoke"), "INVALID_SCOPE");
            } else {
                if (args.has("scope")) throw new IOException("INVALID_ARGUMENT");
                if (!(args.opt("permission") instanceof String permission) || permission.length() > 256
                        || !permission.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) throw new IOException("INVALID_PERMISSION");
            }
        }
        return args;
    }
    private static String option(JSONObject args, String key, String fallback, Set<String> choices, String code) throws IOException {
        Object value = args.has(key) ? args.opt(key) : fallback;
        if (!(value instanceof String text) || !choices.contains(text)) throw new IOException(code);
        return text;
    }
    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input, false); String action = args.getString("action");
        if (READS.contains(action)) throw new IOException("APPS_ACTION_UNSUPPORTED");
        if (action.equals("launch")) WorkspacePolicy.requireAppAllowed(args.getString("packageName"));
        JSONObject resolved = callProvider("resolve_action", args);
        if (!args.getString("packageName").equals(resolved.getString("packageName"))) throw new IOException("APPS_PROVIDER_ERROR");
        String identity = resolved.getString("appIdentity");
        if (!identity.matches("[a-f0-9]{64}")) throw new IOException("APPS_PROVIDER_ERROR");
        args.put("appIdentity", identity);
        JSONArray details = new JSONArray().put("App: " + display(resolved.getString("appName")))
                .put("Package: " + args.getString("packageName"));
        if (action.equals("launch")) {
            args.put("launchActivity", resolved.getString("launchActivity"));
            details.put("Launcher activity: " + resolved.getString("launchActivity"));
        } else {
            details.put("Permission system: " + args.getString("target"))
                    .put("Permission: " + args.getString(args.getString("target").equals("taku") ? "scope" : "permission"))
                    .put("Requested state: " + args.getString("state"));
        }
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS) throw new IOException("TOO_LARGE_TO_CONFIRM");
        return new Approval(args, details);
    }
    private static String display(String value) { return value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " "); }
    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        if (input == null || !input.has("action")) return PhoneAppCatalog.query(input == null ? new JSONObject() : input);
        JSONObject args = payload(input, true); String action = args.getString("action"); args.remove("action");
        if (action.equals("launch")) WorkspacePolicy.requireAppAllowed(args.getString("packageName"));
        if (PERMISSIONS.contains(action)) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty()) throw new IOException("APPS_CONFIRMATION_REQUIRED");
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        return callProvider(action, args);
    }

    /** Only the trusted Assistant socket enters here; even that caller needs a provider-consumed voucher. */
    static JSONObject runtimePermission(JSONObject input) throws Exception {
        JSONObject request = new JSONObject(input.toString()); JSONObject confirmation = request.optJSONObject("confirmation");
        request.remove("confirmation"); request = payload(request, true);
        if (!requiresVoucher(request) || !request.optString("target").equals("android")) throw new IOException("INVALID_TARGET");
        if (confirmation == null || confirmation.optString("voucher").isEmpty()) throw new IOException("APPS_CONFIRMATION_REQUIRED");
        request.put("confirmation", confirmation);
        int user = PhoneAppCatalog.currentUser();
        JSONObject authorized = callProvider(user, "consume_permission_voucher", request);
        for (String field : new String[]{"action", "packageName", "permission", "state", "appIdentity", "target"})
            if (!request.getString(field).equals(authorized.optString(field))) throw new IOException("APPS_CONFIRMATION_REQUIRED");
        if (!authorized.optBoolean("authorized") || authorized.getInt("userId") != user || authorized.getInt("uid") / 100000 != user
                || authorized.getInt("uid") % 100000 < 10000) throw new IOException("APPS_CONFIRMATION_REQUIRED");
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        String pkg = request.getString("packageName"), permission = request.getString("permission"), state = request.getString("state");
        // Argument vector only, no shell interpolation. SELinux/DAC/platform refusal is never success.
        try {
            String output = MemoryBridge.command("/system/bin/pm", state, "--user", Integer.toString(user), pkg, permission);
            if (output.contains("Exception") || output.contains("Error:")) throw new IOException("PERMISSION_MODIFICATION_UNAVAILABLE");
        } catch (Exception denied) { throw new IOException("PERMISSION_MODIFICATION_UNAVAILABLE", denied); }
        JSONObject after = callProvider(user, "permissions", new JSONObject().put("packageName", pkg));
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        if (!request.getString("appIdentity").equals(after.getString("appIdentity"))) throw new IOException("APP_CHANGED");
        JSONArray permissions = after.getJSONObject("runtimePermissions").getJSONArray("permissions"); Boolean granted = null;
        for (int i = 0; i < permissions.length(); i++) if (permission.equals(permissions.getJSONObject(i).getString("name")))
            granted = permissions.getJSONObject(i).getBoolean("granted");
        if (granted == null || granted != state.equals("grant")) throw new IOException("PERMISSION_UPDATE_NOT_VERIFIED");
        return new JSONObject().put("packageName", pkg).put("target", "android").put("permission", permission)
                .put("state", state).put("granted", granted).put("verified", true);
    }
    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        int user = PhoneAppCatalog.currentUser(); JSONObject result = callProvider(user, method, args);
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        return result;
    }
    private static JSONObject callProvider(int user, String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(user),
                "--uri", "content://org.agentos.assistant.apps", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("APPS_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "APPS_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", enumeration("list", "details", "permissions", "launch", "set_permission", "revoke_permission"))
                .put("query", PhoneNativeTools.string(200)).put("packageName", PhoneNativeTools.string(200))
                .put("scope", enumeration("user", "system", "all", "memory.read", "memory.write", "taku.control", "taku.agent.invoke"))
                .put("sort", enumeration("name", "package", "installedAt", "updatedAt"))
                .put("target", enumeration("taku", "android")).put("permission", PhoneNativeTools.string(256))
                .put("state", enumeration("allow", "deny", "default", "grant", "revoke"))
                .put("launchableOnly", new JSONObject().put("type", "boolean"))
                .put("includeDisabled", new JSONObject().put("type", "boolean"))
                .put("offset", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 4096))
                .put("limit", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 100));
        return new JSONObject().put("type", "function").put("name", "apps")
                .put("description", "Discover actual apps on this Android device/current user before choosing apps. Omitting action preserves legacy launcher discovery: query?, offset=0, limit=20 (1..50), existing catalog and policy metadata unchanged. With action=list: scope=user|system|all (default user), query substring in name/package including Chinese, launchableOnly=false, includeDisabled=true, sort=name|package|installedAt|updatedAt (time newest first), offset=0 (0..4096), limit=50 (1..100); deterministic package ties, total/nextOffset and app metadata. details/permissions require packageName, expose actual PackageManager metadata, measured storage or an unavailable reason, requested dangerous runtime permissions, and read-only Taku permission peeks. Fixed/revocable flags unavailable via public SDK are null, not assumed. launch opens the main-screen launcher, respects WorkspacePolicy, asks in ask and runs in full. set_permission/revoke_permission ALWAYS require native single-use confirmation, even full; all writes blocked readOnly. target=taku uses scope=memory.read|memory.write|taku.control|taku.agent.invoke with state=allow|deny|default; taku.root is protected/manual-only. target=android requires a declared dangerous permission and state=grant|revoke. revoke_permission implies deny/revoke. Protected/system UID/platform-signed/shared UID targets cannot be modified. Runtime changes use provider-consumed vouchers, broker pm, and verified read-back; platform refusal is an error. No confirmation fields accepted from the model. Do not call confirm_action separately. Installed/launchable do not imply login or business capabilities. See taku-open-access references/apps.md.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields).put("additionalProperties", false));
    }
    private static JSONObject enumeration(String... values) throws Exception { return new JSONObject().put("type", "string").put("enum", new JSONArray(values)); }
    private AppsBridge() {}
}
