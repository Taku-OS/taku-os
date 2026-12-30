package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Native recorder tools; opening the microphone and trashing always need exact approval. */
final class RecorderBridge {
    private static final Set<String> READS = Set.of("status", "playback_status", "list", "get");
    private static final Map<String, Set<String>> FIELDS = Map.ofEntries(
            Map.entry("status", Set.of()), Map.entry("playback_status", Set.of()),
            Map.entry("play", Set.of("recordingId", "positionMs")), Map.entry("pause", Set.of()), Map.entry("stop_playback", Set.of()),
            Map.entry("list", Set.of("query", "includeTrashed", "limit", "offset")), Map.entry("get", Set.of("recordingId")),
            Map.entry("start", Set.of("title", "maxDurationSeconds")), Map.entry("stop", Set.of("sessionId")),
            Map.entry("trash", Set.of("recordingId")), Map.entry("restore", Set.of("recordingId")));
    record Approval(JSONObject arguments, JSONArray details) {}

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) {
        return args != null && Set.of("start", "trash").contains(args.optString("action"));
    }
    static boolean requiresVoucher(JSONObject args) {
        return args != null && "start".equals(args.optString("action"));
    }
    static String approvalReason(JSONObject args) {
        return switch (args.optString("action")) {
            case "start" -> "Open the microphone and start a voice recording? A visible notification will remain active until stopped.";
            case "trash" -> "Move this voice recording to the system Trash for 30 days?";
            case "play" -> "Play this voice memo through the phone audio output?";
            case "pause" -> "Pause voice memo playback?";
            case "stop_playback" -> "Stop voice memo playback?";
            case "restore" -> "Restore this voice recording from the system Trash?";
            default -> "Stop and save this voice recording?";
        };
    }

    private static JSONObject payload(JSONObject input) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !FIELDS.containsKey(action))
            throw new IOException("RECORDER_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject args = new JSONObject().put("action", action);
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.equals("action")) continue;
            if (!FIELDS.get(action).contains(key)) throw new IOException("INVALID_ARGUMENT");
            args.put(key, input.get(key));
        }
        if (Set.of("get", "trash", "restore").contains(action)) integer(args.opt("recordingId"), 1, Long.MAX_VALUE, "INVALID_RECORDING_ID");
        if (action.equals("play") && args.has("recordingId")) integer(args.opt("recordingId"), 1, Long.MAX_VALUE, "INVALID_RECORDING_ID");
        if (args.has("positionMs")) integer(args.opt("positionMs"), 0, Long.MAX_VALUE, "INVALID_POSITION");
        if (args.has("title")) text(args.opt("title"), 100, "INVALID_TITLE");
        if (args.has("sessionId")) {
            String id = text(args.opt("sessionId"), 128, "INVALID_SESSION_ID");
            if (id.isBlank() || id.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
                throw new IOException("INVALID_SESSION_ID");
        }
        if (args.has("query")) text(args.opt("query"), 256, "INVALID_QUERY");
        if (args.has("maxDurationSeconds")) integer(args.opt("maxDurationSeconds"), 1, 3600, "INVALID_MAX_DURATION");
        if (args.has("limit")) integer(args.opt("limit"), 1, 50, "INVALID_LIMIT");
        if (args.has("offset")) integer(args.opt("offset"), 0, Integer.MAX_VALUE, "INVALID_OFFSET");
        if (args.has("includeTrashed") && !(args.opt("includeTrashed") instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
        return args;
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }
    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = payload(input);
        String action = args.getString("action");
        JSONArray details = new JSONArray();
        switch (action) {
            case "start" -> {
                if (!args.has("title")) args.put("title", "Recording_" + System.currentTimeMillis());
                if (!args.has("maxDurationSeconds")) args.put("maxDurationSeconds", 300);
                details.put("Title: " + display(args.getString("title")))
                        .put("Maximum duration: " + args.getInt("maxDurationSeconds") + " seconds")
                        .put("Target folder: Recordings/ (filename strips controls/path separators; empty titles use Recording_<timestamp>)");
            }
            case "trash", "restore" -> {
                JSONObject row = callProvider("resolve_item", new JSONObject().put("recordingId", args.get("recordingId")));
                if (row.getLong("id") != args.getLong("recordingId")) throw new IOException("RECORDER_PROVIDER_ERROR");
                details.put("Action: " + action).put("Recording ID: " + row.getLong("id"));
                for (String key : new String[]{"title", "displayName", "relativePath", "durationMs", "sizeBytes"})
                    details.put(key + ": " + display(row.get(key).toString()));
            }
            case "stop" -> {
                JSONObject status = callProvider("status", new JSONObject());
                JSONObject session = status.optJSONObject("activeSession");
                boolean retry = session == null;
                if (retry) {
                    session = status.optJSONObject("pendingSave");
                    if (session == null) throw new IOException("NO_ACTIVE_RECORDING");
                    if (!args.has("sessionId")) throw new IOException("RECORDER_SAVE_PENDING");
                }
                String id = session.getString("sessionId");
                if (args.has("sessionId") && !id.equals(args.getString("sessionId"))) throw new IOException("RECORDING_SESSION_MISMATCH");
                args.put("sessionId", id);
                details.put(retry ? "Retry saving this recording without opening the microphone." : "Stop and save the active recording.");
                for (String key : new String[]{"sessionId", "title", "startedAtMs", "elapsedMs", "maxDurationSeconds"})
                    details.put(key + ": " + display(session.get(key).toString()));
            }
            case "play", "pause", "stop_playback" -> {
                JSONObject playback = callProvider("playback_status", new JSONObject());
                if (!action.equals("play") && playback.optString("state").equals("idle")
                        || action.equals("pause") && !playback.optString("state").equals("playing")) throw new IOException("NO_ACTIVE_PLAYBACK");
                if (action.equals("play")) {
                    if (!args.has("recordingId")) {
                        if (!playback.optString("state").equals("paused")) throw new IOException("NO_ACTIVE_PLAYBACK");
                        args.put("recordingId", playback.getLong("recordingId"));
                        if (!args.has("positionMs")) args.put("positionMs", playback.getLong("positionMs"));
                    }
                    JSONObject memo = callProvider("resolve_item", new JSONObject().put("recordingId", args.getLong("recordingId")));
                    if (memo.getLong("id") != args.getLong("recordingId")) throw new IOException("RECORDER_PROVIDER_ERROR");
                    if (memo.optBoolean("isTrashed")) throw new IOException("RECORDING_IS_TRASHED");
                    details.put("Recording: " + display(memo.getString("title"))).put("Recording ID: " + args.getLong("recordingId"));
                    if (args.has("positionMs")) details.put("Position: " + args.getLong("positionMs") + " ms");
                }
                details.put(approvalReason(args));
            }
            default -> throw new IOException("RECORDER_ACTION_UNSUPPORTED");
        }
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS)
            throw new IOException("TOO_LARGE_TO_CONFIRM");
        return new Approval(args, details);
    }
    /** Escape controls visibly rather than letting recording metadata reshape the confirmation. */
    private static String display(String value) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR)
                result.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else result.append(c);
        }
        return result.toString();
    }
    private static long integer(Object value, long min, long max, String code) throws IOException {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < min || ((Number) value).longValue() > max)
            throw new IOException(code);
        return ((Number) value).longValue();
    }
    private static String text(Object value, int max, String code) throws IOException {
        if (!(value instanceof String text) || text.length() > max) throw new IOException(code);
        return text;
    }
    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }

    /** Confirmation travels separately from model arguments, only from NativeBridge's pending-card table. */
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        JSONObject args = payload(input);
        String action = args.getString("action"); args.remove("action");
        if (action.equals("start")) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty()
                    || !args.has("title") || !args.has("maxDurationSeconds")) {
                throw new IOException("RECORDER_CONFIRMATION_REQUIRED");
            }
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        if ("play".equals(action)) return NativeProviderCall.call("content://org.agentos.assistant.recorder",
                action, args, "RECORDER_SOURCE_UNAVAILABLE", "RECORDER_PROVIDER_ERROR");
        return callProvider(action, args);
    }
    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.agentos.assistant.recorder", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("RECORDER_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "RECORDER_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", new JSONObject().put("type", "string")
                .put("enum", new JSONArray(new String[]{"status", "list", "get", "start", "stop", "trash", "restore", "playback_status", "play", "pause", "stop_playback"})))
                .put("recordingId", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("positionMs", new JSONObject().put("type", "integer").put("minimum", 0))
                .put("title", PhoneNativeTools.string(100)).put("sessionId", PhoneNativeTools.string(128).put("minLength", 1))
                .put("query", PhoneNativeTools.string(256))
                .put("includeTrashed", new JSONObject().put("type", "boolean").put("default", false))
                .put("maxDurationSeconds", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 3600).put("default", 300))
                .put("limit", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 50).put("default", 20))
                .put("offset", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0));
        return new JSONObject().put("type", "function").put("name", "recorder")
                .put("description", "Play shared voice memos with play (recordingId, optional positionMs), pause, stop_playback and playback_status. Resume a paused memo with play and no recordingId. Record voice memos and manage the authoritative MediaStore Recordings/ library shared with LineageOS Recorder. Use this tool or CLI instead of tapping Recorder. status reports recording, activeSession (including elapsedMs), recordingsCount excluding trash and micPermissionGranted. list supports query over title/displayName/relativePath, includeTrashed=false, limit=20 (1..50), offset=0, newest modified first then id descending; returns items,total,nextOffset. get/trash/restore need recordingId >0; get includes trash. Items expose id,title,displayName,relativePath,mimeType,durationMs,sizeBytes,dateAddedMs,dateModifiedMs,isTrashed,contentUri. start takes optional title <=100 chars and maxDurationSeconds=300 (1..3600), captures AAC-LC in M4A up to 64 MiB, posts a visible microphone notification with Stop, and automatically stops/saves at the deadline. stop optionally matches sessionId and returns stopped,sessionId,recording. When pending=true poll status for activeSession, pendingSave or lastResult. Retry a PENDING_SAVE using stop with its exact sessionId. Report interrupted audio and warnings, including CAPTURE_SILENCED. recordingsCount is null while busy. start ALWAYS requires a live, single-use UI confirmation voucher bound to the exact title and maxDurationSeconds (CLI cannot bypass approval), and trash ALWAYS needs native approval, including full mode; stop/restore ask in ask mode. All writes are blocked read-only. Do not call confirm_action separately. Trash/restore are idempotent verified MediaStore changes; no permanent delete. Never touches Music/Ringtones/Alarms/Notifications. Only this tool's active session is stoppable; external Recorder sessions are not exposed by upstream. Permission/source failures are not empty results.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private RecorderBridge() {}
}
