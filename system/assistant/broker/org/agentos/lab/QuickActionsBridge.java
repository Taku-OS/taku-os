package org.agentos.lab;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.agentos.assistant.QuickActionsLogic;
import org.json.JSONArray;
import org.json.JSONObject;

/** Current-user quick actions, with provider-enforced one-time approvals for recording and wallpaper. */
final class QuickActionsBridge {
    record Approval(JSONObject arguments, JSONArray details) {}
    static boolean observation(JSONObject args) { return args != null && QuickActionsLogic.READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && QuickActionsLogic.SENSITIVE.contains(args.optString("action")); }
    static boolean requiresVoucher(JSONObject args) { return requiresApproval(args); }
    static String approvalReason(JSONObject args) {
        return switch (args.optString("action")) {
            case "screen_record_start" -> "Record the current screen as silent video? A visible notification remains until recording stops.";
            case "screen_record_stop" -> "Stop and save this screen recording?";
            case "wallpaper_set" -> "Apply this image as the phone wallpaper?";
            case "clipboard_set" -> "Replace the system clipboard?";
            case "clipboard_clear" -> "Clear the system clipboard?";
            default -> "Capture the current screen and save it to the photo library?";
        };
    }
    static JSONObject payload(JSONObject input, boolean frozen) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action)) throw new IOException("QUICK_ACTIONS_ACTION_UNSUPPORTED");
        if (input.toString().length() > 128_000) throw new IOException("REQUEST_TOO_LARGE");
        Map<String, Object> fields = new LinkedHashMap<>();
        for (var keys = input.keys(); keys.hasNext();) { String key = keys.next(); if (!key.equals("action")) fields.put(key, input.get(key)); }
        try { return new JSONObject(QuickActionsLogic.arguments(action, fields, frozen)).put("action", action); }
        catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage(), invalid); }
    }
    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input, false); String action = args.getString("action");
        int user = PhoneAppCatalog.currentUser();
        JSONArray details = new JSONArray();
        switch (action) {
            case "screen_record_start" -> {
                args.put("title", QuickActionsLogic.title(args.has("title") ? args.getString("title") : null, System.currentTimeMillis()));
                args.put("withAudio", false).put("relativePath", SensitiveActionConfirmation.SCREEN_RECORD_FOLDER);
                details.put("Title: " + QuickActionsLogic.display(args.getString("title")))
                        .put("Maximum duration: " + args.getInt("maxDurationSeconds") + " seconds")
                        .put("Silent video; no audio or microphone capture. Folder: " + args.getString("relativePath"));
            }
            case "screen_record_stop" -> {
                JSONObject status = callProvider(user, "screen_record_status", new JSONObject());
                JSONObject session = status.optJSONObject("activeSession");
                if (!status.optBoolean("recording") || session == null) throw new IOException("NO_ACTIVE_RECORDING");
                String id = session.getString("sessionId");
                if (args.has("sessionId") && !id.equals(args.getString("sessionId"))) throw new IOException("RECORDING_SESSION_MISMATCH");
                args.put("sessionId", id).put("title", session.getString("title"));
                for (String key : new String[]{"sessionId", "title", "startedAtMs", "elapsedMs", "maxDurationSeconds"})
                    details.put(key + ": " + QuickActionsLogic.display(session.get(key).toString()));
            }
            case "wallpaper_set" -> {
                JSONObject image = callProvider(user, "resolve_action", args);
                if (args.getLong("mediaId") != image.getLong("mediaId") || !args.getString("target").equals(image.getString("target")))
                    throw new IOException("QUICK_ACTIONS_PROVIDER_ERROR");
                String digest = image.getString("imageSha256");
                if (!digest.matches("[a-f0-9]{64}")) throw new IOException("QUICK_ACTIONS_PROVIDER_ERROR");
                for (String key : QuickActionsLogic.IMAGE_FIELDS) args.put(key, image.get(key));
                details.put("Volume: " + QuickActionsLogic.display(image.getString("volumeName")) + " / revision " + image.getLong("generationModified"))
                        .put("Folder: " + QuickActionsLogic.display(image.getString("relativePath")))
                        .put("Format: " + QuickActionsLogic.display(image.getString("mimeType")) + " / " + image.getInt("width") + " × " + image.getInt("height"));
                for (String key : new String[]{"mediaId", "target", "displayName", "imageSha256"})
                    details.put(key + ": " + QuickActionsLogic.display(args.get(key).toString()));
            }
            case "clipboard_set" -> {
                String text = args.getString("text"), label = args.getString("label");
                boolean masked = args.getBoolean("sensitive") || QuickActionsLogic.secret(text) || QuickActionsLogic.secret(label);
                details.put("Characters: " + text.length()).put("Sensitive flag: " + args.getBoolean("sensitive"))
                        .put("Label: " + (masked ? "[redacted]" : QuickActionsLogic.display(label)))
                        .put("Preview: " + (masked ? "[redacted]" : QuickActionsLogic.display(QuickActionsLogic.truncate(text, 200))
                                + (text.length() > 200 ? "…" : "")));
            }
            case "clipboard_clear" -> details.put("Clears the authoritative Android clipboard.");
            case "screenshot" -> details.put("Current display; PNG saved to Pictures/Screenshots/ in the shared photo library.");
            default -> throw new IOException("QUICK_ACTIONS_ACTION_UNSUPPORTED");
        }
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS) throw new IOException("TOO_LARGE_TO_CONFIRM");
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        return new Approval(args.put("approvedUser", user), details);
    }
    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        int user = PhoneAppCatalog.currentUser();
        JSONObject frozen = new JSONObject();
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!key.equals("approvedUser")) frozen.put(key, input.get(key));
            else if (!Integer.valueOf(user).equals(input.get(key))) throw new IOException("ANDROID_USER_CHANGED");
        }
        JSONObject args = payload(frozen, true); String action = args.getString("action"); args.remove("action");
        if (QuickActionsLogic.SENSITIVE.contains(action)) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty()
                    || action.equals("screen_record_start") && (!input.has("title") || !input.has("maxDurationSeconds"))
                    || action.equals("wallpaper_set") && !args.has("imageSha256")) throw new IOException("QUICK_ACTIONS_CONFIRMATION_REQUIRED");
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        JSONObject result = callProvider(user, action, args);
        if (PhoneAppCatalog.currentUser() != user) throw new IOException("ANDROID_USER_CHANGED");
        return result;
    }
    static JSONObject callProvider(int user, String method, JSONObject args) throws Exception {
        JSONObject submitted = request(user, method, args);
        return NativeProviderCall.await(submitted, (action, ticket) -> {
            try { return request(user, action, ticket); }
            catch (IOException failure) {
                // A lost poll response is not permission to submit the mutation again.
                if (action.equals("operation/status") && ("QUICK_ACTIONS_SOURCE_UNAVAILABLE".equals(failure.getMessage())
                        || !QuickActionsLogic.ERRORS.contains(String.valueOf(failure.getMessage())))) {
                    try { request(user, "operation/cancel", ticket); } catch (Exception ignored) {}
                }
                throw failure;
            }
        });
    }
    private static JSONObject request(int user, String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(user),
                "--uri", "content://org.agentos.assistant.quick-actions", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("QUICK_ACTIONS_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "QUICK_ACTIONS_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", enumeration("screenshot", "screen_record_start", "screen_record_stop", "screen_record_status",
                        "clipboard_get", "clipboard_set", "clipboard_clear", "wallpaper_get", "wallpaper_set"))
                .put("title", PhoneNativeTools.string(100)).put("sessionId", PhoneNativeTools.string(128).put("minLength", 1))
                .put("maxDurationSeconds", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 180).put("default", 30))
                .put("text", PhoneNativeTools.string(16_384).put("minLength", 1)).put("label", PhoneNativeTools.string(100))
                .put("sensitive", new JSONObject().put("type", "boolean").put("default", false))
                .put("mediaId", new JSONObject().put("type", "integer").put("minimum", 1)).put("target", enumeration("home", "lock", "both"));
        return new JSONObject().put("type", "function").put("name", "quick_actions")
                .put("description", "System quick actions using the authoritative Android screen, clipboard, wallpaper and MediaStore. screenshot saves PNG to Pictures/Screenshots/, returns verified media metadata and photos readUri. screen_record_start records SILENT video (no audio) with title<=100 and maxDurationSeconds=30 (1..180); one active session, visible foreground notification, automatic save at deadline to Movies/ScreenRecordings/. screen_record_stop optionally matches sessionId and saves MP4; screen_record_status returns recording,finalizing,activeSession with sessionId,title,startedAtMs,elapsedMs,maxDurationSeconds and lastCompleted. clipboard_get redacts flagged sensitive content and detected OTP/credential patterns; oversized items are redacted, safe text is truncated at 16384 characters with original charLength. clipboard_set needs nonempty text<=16384, label<=100 default Taku, sensitive=false; clipboard_clear clears it. wallpaper_get reports actual IDs, colors, live wallpaper metadata and capabilities, no fabricated file paths. wallpaper_set uses an existing nontrashed Images mediaId, target=both|home|lock (default both), readable image <=32 MiB; approval freezes metadata and SHA-256, changed bytes or metadata invalidate approval. screen_record_start and wallpaper_set ALWAYS require native single-use approval even in full; raw provider calls cannot bypass it. Other writes ask in ask and run in full; all writes blocked readOnly. The three get/status actions are observations. Do not supply confirmation/internal fields or call confirm_action separately. See taku-open-access references/quick-actions.md.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields).put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private static JSONObject enumeration(String... values) throws Exception { return new JSONObject().put("type", "string").put("enum", new JSONArray(values)); }
    private QuickActionsBridge() {}
}
