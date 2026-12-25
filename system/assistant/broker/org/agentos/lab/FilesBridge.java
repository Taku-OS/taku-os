package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local shared-file operations; trash always requires a native approval card. */
final class FilesBridge {
    private static final Set<String> READS = Set.of("list", "get", "read_text");
    private static final Set<String> ACTIONS = Set.of("list", "get", "read_text", "trash", "restore");

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && args.optString("action").equals("trash"); }

    static String approvalReason(JSONObject args) {
        return args != null && args.optString("action").equals("restore")
                ? "Allow restoring this file from the system Trash?" : "Allow moving this file to the system Trash for 30 days?";
    }

    record Approval(JSONObject arguments, JSONArray details) {}

    static Approval prepareApproval(JSONObject input) throws Exception {
        int user = PhoneAppCatalog.currentUser();
        JSONObject args = new JSONObject(input.toString()).put("approvedUser", user);
        args.remove("expectedRevision");
        String action = args.optString("action");
        if (!Set.of("trash", "restore").contains(action)) throw new IOException("FILES_ACTION_UNSUPPORTED");
        Object id = args.opt("fileId");
        if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0) throw new IOException("INVALID_FILE_ID");
        JSONObject current = callProvider(user, "get", new JSONObject().put("fileId", id).put("includeTrashed", true));
        if (current.optLong("fileId") != ((Number) id).longValue() || current.optString("revision").isBlank())
            throw new IOException("FILE_CHANGED");
        args.put("expectedRevision", current.getString("revision"));
        JSONObject shown = new JSONObject();
        for (String field : new String[]{"fileId", "displayName", "relativePath", "mimeType", "sizeBytes"}) shown.put(field, current.get(field));
        String value = action + ": " + shown;
        StringBuilder escaped = new StringBuilder();
        // JSON escapes line breaks; escape bidi controls too, without truncating filenames.
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.getType(c) == Character.FORMAT) escaped.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else escaped.append(c);
        }
        JSONArray details = new JSONArray();
        for (int start = 0; start < escaped.length();) {
            if (details.length() >= OffDevicePolicy.DETAILS) throw new IOException("TOO_LARGE_TO_CONFIRM");
            int end = Math.min(escaped.length(), start + 1900);
            if (end < escaped.length() && Character.isHighSurrogate(escaped.charAt(end - 1)) && Character.isLowSurrogate(escaped.charAt(end))) end--;
            details.put(escaped.substring(start, end)); start = end;
        }
        return new Approval(args, details);
    }

    static JSONObject control(JSONObject input) throws Exception {
        if (input == null || !ACTIONS.contains(input.optString("action"))) throw new IOException("FILES_ACTION_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String action = args.getString("action"); args.remove("action");
        int user = PhoneAppCatalog.currentUser();
        if ((action.equals("trash") || action.equals("restore") && args.has("approvedUser"))
                && (args.optInt("approvedUser", -1) != user || args.optString("expectedRevision").isBlank()))
            throw new IOException("FILE_CHANGED");
        args.remove("approvedUser");
        return callProvider(user, action, args);
    }

    private static JSONObject callProvider(int user, String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(user),
                "--uri", "content://org.agentos.assistant.files", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("FILES_SOURCE_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "FILES_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"list", "get", "read_text", "trash", "restore"})))
                .put("fileId", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("collection", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"all", "downloads", "documents"})))
                .put("query", PhoneNativeTools.string(256)).put("extension", PhoneNativeTools.string(16).put("pattern", "^[a-zA-Z0-9]{1,16}$"))
                .put("mimePrefix", PhoneNativeTools.string(128).put("pattern", "^[a-zA-Z0-9.+/-]{1,128}$"))
                .put("preset", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"today", "yesterday", "last_7_days"})))
                .put("from", new JSONObject().put("type", "integer")).put("to", new JSONObject().put("type", "integer"))
                .put("limit", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 50).put("default", 20))
                .put("offset", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0))
                .put("includeTrashed", new JSONObject().put("type", "boolean"))
                .put("maxBytes", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 131072).put("default", 65536));
        return new JSONObject().put("type", "function").put("name", "files")
                .put("description", "Find downloaded files/PDFs/documents and read text in the authoritative Android MediaStore. ALWAYS use this tool or CLI; NEVER open the Files app to scroll/tap. Scope is visible shared Download/ and Documents/ only, excluding pending/hidden files and other directories. list defaults collection all, no time restriction, newest first by modified time (added time fallback), then fileId descending. Optional case-insensitive query across displayName/relativePath/mimeType, extension without dot, mimePrefix, includeTrashed (default false), limit 1..50 (default 20), offset >=0. Use preset today/yesterday/last_7_days in device timezone or both from/to epoch milliseconds [from,to). Returns items,total,limit,offset,nextOffset,timezone. get needs fileId >0 and includes trash by default. Records include metadata, textReadable and readUri for non-trashed files; content read on readUri provides a read-only binary snapshot (1..32 MiB), including PDFs. read_text requires fileId and a non-trashed UTF-8 text file <=1 MiB; maxBytes 1..131072 defaults 65536, clips at a UTF-8 boundary and returns bytesRead,truncated,text. PDF/binary read_text fails FILE_NOT_TEXT. trash uses system Trash with 30-day expiry, never hard-deletes; restore clears trash/expiry. Both return verified metadata. On FILE_CHANGED, re-read and request fresh approval. trash ALWAYS asks native approval showing filename/path/MIME/size; restore asks in ask mode. Every write is blocked in read-only conversations. Do not call confirm_action separately. Permission errors are never empty results.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private FilesBridge() {}
}
