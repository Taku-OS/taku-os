package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Live notification reads and mandatory, generation-pinned, UI-vouchered approvals for every mutation. */
final class NotificationsBridge {
    private static final Set<String> READS = Set.of("status", "list", "get");
    private static final Set<String> WRITES = Set.of("dismiss", "act", "reply");
    private static final Map<String, Set<String>> USER_FIELDS = Map.of("status", Set.of(), "get", Set.of("key"),
            "list", Set.of("packageName", "query", "includeOngoing", "includeGroupSummary", "clearableOnly", "limit", "offset"),
            "dismiss", Set.of("key"), "act", Set.of("key", "actionIndex"), "reply", Set.of("key", "actionIndex", "text"));
    private static final Map<String, Set<String>> FROZEN_FIELDS = Map.of(
            "dismiss", Set.of("key", "generation"),
            "act", Set.of("key", "generation", "actionIndex", "actionTitle"),
            "reply", Set.of("key", "generation", "actionIndex", "actionTitle", "text"));
    record Approval(JSONObject arguments, JSONArray details) {}

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && WRITES.contains(args.optString("action")); }
    static boolean requiresVoucher(JSONObject args) { return requiresApproval(args); }
    static String approvalReason(JSONObject args) {
        return switch (args.optString("action")) {
            case "dismiss" -> "Dismiss this notification?";
            case "reply" -> "Send this full reply through the notification?";
            default -> "Invoke this notification action?";
        };
    }

    private static JSONObject payload(JSONObject input, boolean allowFrozen) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !USER_FIELDS.containsKey(action))
            throw new IOException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        Set<String> allowed = allowFrozen && FROZEN_FIELDS.containsKey(action) ? FROZEN_FIELDS.get(action) : USER_FIELDS.get(action);
        JSONObject frozen = new JSONObject().put("action", action);
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.equals("action")) continue;
            if (!allowed.contains(key)) throw new IOException("INVALID_ARGUMENT");
            Object value = input.get(key);
            if (!(value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long))
                throw new IOException(key.equals("actionIndex") ? "INVALID_ACTION_INDEX" : "INVALID_ARGUMENT");
            frozen.put(key, value);
        }
        if (!action.equals("status") && !action.equals("list")) {
            if (!(frozen.opt("key") instanceof String key) || key.isBlank() || key.length() > 128 || key.indexOf(0) >= 0)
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
        if (allowFrozen && WRITES.contains(action)) {
            Object gen = frozen.opt("generation");
            if (!(gen instanceof Integer || gen instanceof Long) || ((Number) gen).longValue() <= 0)
                throw new IOException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
            if (!action.equals("dismiss")) {
                if (!(frozen.opt("actionTitle") instanceof String title) || title.length() > 2000 || title.indexOf(0) >= 0)
                    throw new IOException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
            }
        }
        return frozen;
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }
    static Approval prepareApproval(JSONObject args) throws Exception {
        JSONObject request = payload(args, false);
        if (!requiresApproval(request)) throw new IOException("NOTIFICATIONS_ACTION_UNSUPPORTED");
        JSONObject resolved = callProvider("resolve_action", request);
        if (!request.getString("key").equals(resolved.getString("key"))) throw new IOException("NOTIFICATIONS_PROVIDER_ERROR");
        Object genValue = resolved.opt("generation");
        if (!(genValue instanceof Integer || genValue instanceof Long) || ((Number) genValue).longValue() <= 0)
            throw new IOException("NOTIFICATIONS_PROVIDER_ERROR");
        long generation = ((Number) genValue).longValue();
        String action = request.getString("action");
        boolean redacted = resolved.getBoolean("otpRedacted");
        JSONObject frozen = new JSONObject(request.toString()).put("generation", generation);
        if (action.equals("dismiss")) {
            if (!resolved.getBoolean("clearable")) throw new IOException("NOTIFICATION_NOT_CLEARABLE");
        } else {
            if (redacted) throw new IOException("NOTIFICATION_OTP_REDACTED");
            if (resolved.getInt("actionIndex") != request.getInt("actionIndex")) throw new IOException("NOTIFICATIONS_PROVIDER_ERROR");
            if (resolved.getBoolean("isAiAction")) throw new IOException("ACTION_IS_AI_ACTION");
            if (action.equals("reply") != resolved.getBoolean("hasReply"))
                throw new IOException(action.equals("reply") ? "ACTION_NOT_REPLYABLE" : "ACTION_REQUIRES_REPLY");
            String actionTitle = resolved.getString("actionTitle");
            if (actionTitle.length() > 2000 || actionTitle.indexOf(0) >= 0) throw new IOException("NOTIFICATIONS_PROVIDER_ERROR");
            frozen.put("actionTitle", actionTitle);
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

    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }

    /** Confirmation travels separately from model arguments, only from NativeBridge's pending-card table. */
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        JSONObject request = payload(input, true);
        String action = request.getString("action"); request.remove("action");
        if (WRITES.contains(action)) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty())
                throw new IOException("NOTIFICATIONS_CONFIRMATION_REQUIRED");
            request.put("confirmation", new JSONObject(confirmation.toString()));
        }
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
                .put("key", PhoneNativeTools.string(128).put("minLength", 1)).put("packageName", PhoneNativeTools.string(256))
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
                .put("description", "Read live Android notifications through the native listener; use this tool or its content provider instead of scrolling/screenshotting the notification shade. status reports listenerGranted, listenerConnected and activeCount (null if unavailable). list supports packageName, query, includeOngoing=true, includeGroupSummary=false, clearableOnly=false, limit=20 (1..50), offset=0; newest first, total/nextOffset. Each notification uses an irreversible opaque handle key plus a monotonic generation. get requires key. OTP/credential, VISIBILITY_SECRET, and locked VISIBILITY_PRIVATE content is discarded (or projected from publicVersion only while locked), with app-controlled tag/channelId/groupKey stripped; redacted records are searchable ONLY by appName/packageName. dismiss requires a clearable key, returns dismissed and verified (false means removal is unconfirmed). act requires key/actionIndex; reply also requires full nonblank text <=1000 characters without NUL or format controls. Every dismiss/act/reply ALWAYS requires a live, single-use UI confirmation voucher bound to the exact handle, generation, action, and reply text even in full mode and is blocked read-only; CLI calls cannot bypass approval. Do not call confirm_action separately. If the notification updates while waiting for approval, execution fails with NOTIFICATION_CHANGED. AI actions return ACTION_IS_AI_ACTION: use Notification AI actions documented in taku-open-access, not this tool. RemoteInput actions require reply. Invoked/replied means PendingIntent accepted, not app/network delivery; never automatically retry. NOTIFICATION_ACCESS_DISABLED and NOTIFICATION_LISTENER_DISCONNECTED are not empty results. Active notifications only, no history, attachments or custom RemoteViews content.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private NotificationsBridge() {}
}
