package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Live notification reads and mandatory, exact-argument approvals for every mutation. */
final class NotificationsBridge {
    private static final Set<String> READS = Set.of("status", "list", "get");
    private static final Set<String> WRITES = Set.of("dismiss", "act", "reply");
    private static final Map<String, Set<String>> FIELDS = Map.of("status", Set.of(), "get", Set.of("key"),
            "list", Set.of("packageName", "query", "includeOngoing", "includeGroupSummary", "clearableOnly", "limit", "offset"),
            "dismiss", Set.of("key"), "act", Set.of("key", "actionIndex"), "reply", Set.of("key", "actionIndex", "text"));
    record Approval(JSONObject arguments, JSONArray details) {}

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && WRITES.contains(args.optString("action")); }
    static String approvalReason(JSONObject args) {
        return switch (args.optString("action")) {
            case "dismiss" -> "Dismiss this notification?";
            case "reply" -> "Send this full reply through the notification?";
            default -> "Invoke this notification action?";
        };
    }

    private static JSONObject payload(JSONObject input) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !FIELDS.containsKey(action))
            throw new IOException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject frozen = new JSONObject().put("action", action);
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.equals("action")) continue;
            if (!FIELDS.get(action).contains(key)) throw new IOException("INVALID_ARGUMENT");
            Object value = input.get(key);
            if (!(value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long))
                throw new IOException(key.equals("actionIndex") ? "INVALID_ACTION_INDEX" : "INVALID_ARGUMENT");
            frozen.put(key, value);
        }
        if (!action.equals("status") && !action.equals("list")) {
            if (!(frozen.opt("key") instanceof String key) || key.isBlank() || key.length() > 8192 || key.indexOf(0) >= 0)
                throw new IOException("INVALID_KEY");
        }
        if (action.equals("act") || action.equals("reply")) {
            Object value = frozen.opt("actionIndex");
            if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0
                    || ((Number) value).longValue() > Integer.MAX_VALUE) throw new IOException("INVALID_ACTION_INDEX");
        }
        if (action.equals("reply")) {
            try { SmsConfirmation.body(frozen.opt("text")); }
            catch (IllegalArgumentException invalid) { throw new IOException("INVALID_REPLY_TEXT"); }
            if (frozen.getString("text").codePoints().anyMatch(c -> Character.getType(c) == Character.FORMAT))
                throw new IOException("INVALID_REPLY_TEXT");
        }
        return frozen;
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }
    static Approval prepareApproval(JSONObject args) throws Exception {
        JSONObject frozen = payload(args);
        if (!requiresApproval(frozen)) throw new IOException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        JSONObject resolved = callProvider("resolve_action", frozen);
        if (!frozen.getString("key").equals(resolved.getString("key"))) throw new IOException("NOTIFICATIONS_PROVIDER_ERROR");
        String action = frozen.getString("action");
        boolean redacted = resolved.getBoolean("otpRedacted");
        if (action.equals("dismiss")) {
            if (!resolved.getBoolean("clearable")) throw new IOException("NOTIFICATION_NOT_CLEARABLE");
        } else {
            if (redacted) throw new IOException("NOTIFICATION_OTP_REDACTED");
            if (resolved.getInt("actionIndex") != frozen.getInt("actionIndex")) throw new IOException("NOTIFICATIONS_PROVIDER_ERROR");
            if (resolved.getBoolean("isAiAction")) throw new IOException("ACTION_IS_AI_ACTION");
            if (action.equals("reply") != resolved.getBoolean("hasReply"))
                throw new IOException(action.equals("reply") ? "ACTION_NOT_REPLYABLE" : "ACTION_REQUIRES_REPLY");
        }
        JSONArray details = new JSONArray().put("App: " + display(resolved.getString("appName"))
                + " (" + display(resolved.getString("packageName")) + ")")
                .put("Notification: " + (redacted ? "[OTP or secret content redacted]" : display(resolved.getString("title"))))
                .put(action.equals("dismiss") ? "Dismiss this notification." : "Action button: " + display(resolved.getString("actionTitle")));
        if (action.equals("reply")) details.put("Full reply text:\n" + frozen.getString("text"));
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS)
            throw new IOException("TOO_LARGE_TO_CONFIRM");
        return new Approval(frozen, details);
    }
    private static String display(String value) { return value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " "); }

    static JSONObject control(JSONObject input) throws Exception {
        JSONObject request = payload(input);
        String action = request.getString("action"); request.remove("action");
        return callProvider(action, request);
    }
    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.agentos.assistant.notifications", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("NOTIFICATIONS_PROVIDER_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "NOTIFICATIONS_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", new JSONObject().put("type", "string")
                .put("enum", new JSONArray(new String[]{"status", "list", "get", "dismiss", "act", "reply"})))
                .put("key", PhoneNativeTools.string(8192).put("minLength", 1)).put("packageName", PhoneNativeTools.string(256))
                .put("query", PhoneNativeTools.string(256)).put("text", PhoneNativeTools.string(1000).put("minLength", 1));
        for (String key : new String[]{"actionIndex", "offset", "limit"}) {
            JSONObject field = new JSONObject().put("type", "integer").put("minimum", key.equals("limit") ? 1 : 0)
                    .put("maximum", key.equals("limit") ? 50 : Integer.MAX_VALUE);
            if (!key.equals("actionIndex")) field.put("default", key.equals("limit") ? 20 : 0);
            fields.put(key, field);
        }
        for (String key : new String[]{"includeOngoing", "includeGroupSummary", "clearableOnly"})
            fields.put(key, new JSONObject().put("type", "boolean").put("default", key.equals("includeOngoing")));
        return new JSONObject().put("type", "function").put("name", "notifications")
                .put("description", "Read live Android notifications through the native listener; use this tool or its content provider instead of scrolling/screenshotting the notification shade. status reports listenerGranted, listenerConnected and activeCount (null if unavailable). list supports packageName, query, includeOngoing=true, includeGroupSummary=false, clearableOnly=false, limit=20 (1..50), offset=0; newest first, total/nextOffset. get requires key. OTP/credential and VISIBILITY_SECRET content is discarded, including actions; redacted records are searchable ONLY by appName/packageName. dismiss requires a clearable key, returns dismissed and verified (false means removal is unconfirmed). act requires key/actionIndex; reply also requires full nonblank text <=1000 characters without NUL or format controls. Every dismiss/act/reply ALWAYS requires native approval even in full mode and is blocked read-only; do not call confirm_action separately. Approval displays the authoritative app, title, exact button and full reply. AI actions return ACTION_IS_AI_ACTION: use Notification AI actions documented in taku-open-access, not this tool. RemoteInput actions require reply. Invoked/replied means PendingIntent accepted, not app/network delivery; never automatically retry. NOTIFICATION_ACCESS_DISABLED and NOTIFICATION_LISTENER_DISCONNECTED are not empty results. Active notifications only, no history, attachments or custom RemoteViews content.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private NotificationsBridge() {}
}
