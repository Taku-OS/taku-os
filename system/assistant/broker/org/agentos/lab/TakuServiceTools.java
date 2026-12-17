package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Model-facing dynamic tools for Taku Proxy cloud services ({@code taku_service}).
 *
 * <p>Discovery ({@code list_services}, {@code read_docs}) and read-only free endpoints
 * ({@code hyper3d POST /status}) run directly. Billable calls always show a native
 * {@link PhoneConfirmation} card displaying every executed parameter (preserving raw key names,
 * parameter sources, and empty values) and staged file source/hash in full, refusing with
 * {@code TOO_LARGE_TO_CONFIRM} rather than hiding any argument.
 */
final class TakuServiceTools {
    static final String NAMESPACE = "taku_service";
    private static final int CARD_FIELDS = 8;
    private static final int FIELD_CHARS = 500;

    private static final class CardEntry {
        final String key;
        final String formattedValue;
        final String overflowJsonValue;

        CardEntry(String key, String formattedValue, String overflowJsonValue) {
            this.key = key;
            this.formattedValue = formattedValue;
            this.overflowJsonValue = overflowJsonValue;
        }
    }

    private TakuServiceTools() {}

    static JSONObject definition() throws Exception {
        JSONArray tools = new JSONArray();
        tools.put(tool("list_services",
                "Search available Taku Proxy cloud services (e.g. hyper3d, fal, meshy, serpapi, twoslides) from the live catalog. Free, no credits spent.",
                new JSONObject()
                        .put("query", new JSONObject().put("type", "string").put("maxLength", 120)
                                .put("description", "Keyword filter such as \"hyper3d\", \"3d\", or empty string for the first page"))));
        tools.put(tool("read_docs",
                "Read the official endpoint documentation markdown for one Taku Proxy service (e.g. \"hyper3d\"), or empty string for the index. Free, no credits spent.",
                new JSONObject()
                        .put("service", new JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Service id from list_services (e.g. hyper3d), or empty string for index"))));
        tools.put(tool("list_receipts",
                "List recent paid Taku Proxy service call receipts recorded locally by the broker for the signed-in account (requestId, service, path, state, httpStatus, taskUuid, saved). Use after OUTCOME_UNKNOWN or PAID_SAVE_FAILED before considering another paid call. Free, local only.",
                new JSONObject()
                        .put("request_id", new JSONObject().put("type", "string").put("maxLength", 240)
                                .put("description", "Optional X-Request-Id filter, or empty string for all recent receipts"))));
        tools.put(tool("call",
                "Call an endpoint on https://worker.taku.ai/service/<service><path> using the phone owner's Taku account. "
                        + "Read docs first. Free read endpoints (hyper3d /status) run immediately; hyper3d /download requires save_dir and downloads artifacts directly to disk without exposing signed URLs; "
                        + "billable endpoints (such as hyper3d /rodin, 108 credits) show a native confirmation card with every executed argument in full and run only after the user taps Confirm. "
                        + "Pass either json_body (max 32 KiB UTF-8) OR fields_json/files_json (for multipart/form-data uploads from allowed phone paths). "
                        + "Pass save_dir to save artifact manifests or raw binary responses directly into an allowed workspace directory. "
                        + "Never retry a billable call after OUTCOME_UNKNOWN or PAID_SAVE_FAILED without checking status/receipts first.",
                new JSONObject()
                        .put("service", new JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Service id, e.g. hyper3d"))
                        .put("method", new JSONObject().put("type", "string").put("maxLength", 8)
                                .put("description", "HTTP method: POST or GET"))
                        .put("path", new JSONObject().put("type", "string").put("maxLength", 200)
                                .put("description", "Endpoint path starting with /, e.g. /rodin, /status, /download"))
                        .put("json_body", new JSONObject().put("type", "string").put("maxLength", 32768)
                                .put("description", "JSON object string (max 32 KiB UTF-8) for application/json calls, or empty string when using multipart/GET"))
                        .put("fields_json", new JSONObject().put("type", "string").put("maxLength", 16000)
                                .put("description", "JSON object of multipart form fields (e.g. {\"tier\":\"Gen-2.5-High\",\"prompt\":\"...\"}), or empty string"))
                        .put("files_json", new JSONObject().put("type", "string").put("maxLength", 8000)
                                .put("description", "JSON array of multipart files [{\"field\":\"images\",\"path\":\"/data/local/agentos/work/...\"}], or empty string"))
                        .put("query_json", new JSONObject().put("type", "string").put("maxLength", 2048)
                                .put("description", "JSON object of URL query parameters, or empty string"))
                        .put("save_dir", new JSONObject().put("type", "string").put("maxLength", 512)
                                .put("description", "Absolute directory under /data/local/agentos/work or /data/local/agentos/tmp to save returned artifacts/binary output (required for hyper3d /download), or empty string"))
                        .put("request_id", new JSONObject().put("type", "string").put("maxLength", 240)
                                .put("description", "Optional idempotency key for X-Request-Id, or empty string to auto-generate"))));
        return new JSONObject()
                .put("type", "namespace")
                .put("name", NAMESPACE)
                .put("description", "Taku Proxy cloud services (3D generation like Hyper3D Rodin v2, media, and external APIs) authenticated with the user's Taku account.")
                .put("tools", tools);
    }

    private static JSONObject tool(String name, String description, JSONObject properties) throws Exception {
        JSONArray required = new JSONArray();
        for (Iterator<String> keys = properties.keys(); keys.hasNext(); ) required.put(keys.next());
        return new JSONObject()
                .put("type", "function")
                .put("name", name)
                .put("description", description)
                .put("inputSchema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", required)
                        .put("additionalProperties", false));
    }

    static boolean handles(JSONObject call) {
        if (call == null) return false;
        String tool = call.optString("tool");
        return NAMESPACE.equals(call.optString("namespace"))
                || tool.startsWith(NAMESPACE + ".")
                || tool.startsWith(NAMESPACE + "/")
                || tool.startsWith(NAMESPACE + "__");
    }

    /** {@code list_services}, {@code read_docs}, {@code list_receipts}, or {@code call}; empty for anything else. */
    static String name(JSONObject call) {
        String tool = call.optString("tool");
        if (tool.startsWith(NAMESPACE + ".") || tool.startsWith(NAMESPACE + "/")) {
            tool = tool.substring(NAMESPACE.length() + 1);
        } else if (tool.startsWith(NAMESPACE + "__")) {
            tool = tool.substring(NAMESPACE.length() + 2);
        } else if (!NAMESPACE.equals(call.optString("namespace"))) {
            return "";
        }
        return "list_services".equals(tool) || "read_docs".equals(tool)
                || "list_receipts".equals(tool) || "call".equals(tool) ? tool : "";
    }

    /** The local paths a {@link #toCallControl} input uploads, as the broker stages them. */
    static List<String> uploadPaths(JSONObject callControl) {
        List<String> paths = new ArrayList<>();
        JSONArray files = callControl.optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); i++) {
            JSONObject file = files.optJSONObject(i);
            if (file != null && file.opt("path") instanceof String path) paths.add(path.trim());
        }
        return paths;
    }

    /** Converts flat model tool arguments into the structured broker control input for {@code call}. */
    static JSONObject toCallControl(JSONObject input) throws Exception {
        if (input == null) throw new TakuServices.Failure("INVALID_ARGUMENT", "Arguments required");
        JSONObject out = new JSONObject()
                .put("action", "call")
                .put("service", optStringArg(input, "service", "").trim())
                .put("method", optStringArg(input, "method", "POST").trim())
                .put("path", optStringArg(input, "path", "").trim());

        String jsonBody = optStringArg(input, "json_body", "");
        if (!TakuServices.isOnlyJsonWhitespace(jsonBody)) {
            if (jsonBody.getBytes(StandardCharsets.UTF_8).length > TakuServices.MAX_JSON_BODY_BYTES) {
                throw new TakuServices.Failure("PAYLOAD_TOO_LARGE", "json_body exceeds 32 KiB UTF-8 limit");
            }
            out.put("body", parseJsonValue(jsonBody, "json_body"));
        }
        String fieldsJson = optStringArg(input, "fields_json", "");
        if (!TakuServices.isOnlyJsonWhitespace(fieldsJson)) {
            out.put("fields", parseJsonObject(fieldsJson, "fields_json"));
        }
        String filesJson = optStringArg(input, "files_json", "");
        if (!TakuServices.isOnlyJsonWhitespace(filesJson)) {
            out.put("files", parseJsonArray(filesJson, "files_json"));
        }
        String queryJson = optStringArg(input, "query_json", "");
        if (!TakuServices.isOnlyJsonWhitespace(queryJson)) {
            out.put("query", parseJsonObject(queryJson, "query_json"));
        }
        String saveDir = optStringArg(input, "save_dir", "").trim();
        if (!saveDir.isEmpty()) {
            out.put("saveDir", saveDir);
        }
        String requestId = optStringArg(input, "request_id", "").trim();
        if (!requestId.isEmpty()) {
            out.put("requestId", requestId);
        }
        return out;
    }

    static JSONObject run(
            TakuServices services,
            String name,
            JSONObject input,
            boolean confirmed,
            String pin,
            BooleanSupplier cancelled) throws Exception {
        switch (name) {
            case "list_services":
                return services.control(new JSONObject()
                        .put("action", "catalog")
                        .put("query", input.optString("query", "")), cancelled);
            case "read_docs":
                return services.control(new JSONObject()
                        .put("action", "docs")
                        .put("service", input.optString("service", "")), cancelled);
            case "list_receipts":
                return services.control(new JSONObject()
                        .put("action", "receipts")
                        .put("requestId", input.optString("request_id", "")), cancelled);
            case "call":
                JSONObject call = toCallControl(input);
                if (confirmed) {
                    call.put("confirmed", true);
                    if (pin != null && !pin.isEmpty()) call.put("pin", pin);
                }
                return services.control(call, cancelled);
            default:
                throw new TakuServices.Failure("UNKNOWN_TOOL", "Unknown taku_service tool");
        }
    }

    static String refusal(String mode, TakuServices.CallIntent intent) {
        return refusal(mode, intent.free, intent.writesDisk, intent.uploadsFiles, intent.service, intent.path);
    }

    static String refusal(String mode, TakuServices.PreparedCall call) {
        return refusal(mode, call.free, call.writesDisk, call.uploadsFiles, call.service, call.path);
    }

    static String refusal(String mode, boolean free, boolean writesDisk, boolean uploadsFiles, String service, String path) {
        if ("readOnly".equals(mode)) {
            if (!free) {
                return "This conversation is read-only; billable call /service/" + service + path + " was blocked. Nothing was charged";
            }
            if (writesDisk || uploadsFiles) {
                return "This conversation is read-only; service call /service/" + service + path + " writes or uploads files and was blocked";
            }
            return "This conversation is read-only; external service call /service/" + service + path + " sends request data off the device and was blocked";
        }
        return null;
    }

    static boolean requiresConfirmation(String mode, TakuServices.CallIntent intent) {
        return !intent.free || "ask".equals(mode);
    }

    static boolean requiresConfirmation(String mode, TakuServices.PreparedCall call) {
        return !call.free || "ask".equals(mode);
    }

    /**
     * Builds the native confirmation card showing every executed parameter in a reversible,
     * injective representation without losing whitespace differences, empty strings, colliding raw
     * keys, long parameter names, or full SHA-256 upload digests.
     */
    static JSONObject card(TakuServices.PreparedCall call) throws Exception {
        String title = cap(clean("Run " + call.service + " " + call.path), 120);
        String acct = clean(call.accountLabel).isEmpty() ? "" : " (" + cap(clean(call.accountLabel), 100) + ")";
        String summary = cap(clean("Taku will call /service/" + call.service + call.path + " on your Taku account" + acct + "."), 300);

        // Ordered list preserving exact parameter source, raw key name, and escaped reversible values.
        List<CardEntry> entries = new ArrayList<>();
        for (Map.Entry<String, String> entry : call.query.entrySet()) {
            String escaped = escapeLiteral(entry.getValue());
            entries.add(new CardEntry("Query." + entry.getKey(), escaped, escaped));
        }
        for (Map.Entry<String, String> entry : call.fields.entrySet()) {
            String escaped = escapeLiteral(entry.getValue());
            entries.add(new CardEntry("Field." + entry.getKey(), escaped, escaped));
        }
        if (call.jsonBody != null && !call.jsonBody.isEmpty()) {
            String escaped = escapeLiteral(call.jsonBody);
            entries.add(new CardEntry("Body", escaped, escaped));
        }
        if (!call.files.isEmpty()) {
            StringBuilder filesDesc = new StringBuilder();
            for (int i = 0; i < call.files.size(); i++) {
                if (i > 0) filesDesc.append("; ");
                TakuServices.UploadFile f = call.files.get(i);
                filesDesc.append(escapeLiteral(f.field)).append(": ")
                        .append(escapeLiteral(f.sourcePath))
                        .append(" as ").append(escapeLiteral(f.filename))
                        .append(" (").append(escapeLiteral(f.contentType)).append(", ")
                        .append(f.length).append(" B, sha256:").append(f.sha256).append(")");
            }
            String desc = filesDesc.toString();
            entries.add(new CardEntry("Files", desc, escapeLiteral(desc)));
        }
        if (call.saveDir != null) {
            String escaped = escapeLiteral(call.saveDir.displayPath);
            entries.add(new CardEntry("Save to", escaped, escaped));
        }
        if (!call.explicitRequestId.isEmpty()) {
            String escaped = escapeLiteral(call.explicitRequestId);
            entries.add(new CardEntry("Request ID", escaped, escaped));
        }

        List<JSONObject> headerRows = new ArrayList<>();
        headerRows.add(row("Estimated cost", call.estimatedCost, "notice"));
        headerRows.add(row("Endpoint", clean(call.method + " /service/" + call.service + call.path), "fact"));
        int capacity = CARD_FIELDS - headerRows.size();

        List<JSONObject> detailRows = null;
        if (entries.isEmpty()) {
            detailRows = Collections.emptyList();
        } else {
            for (int own = entries.size(); own >= 0 && detailRows == null; own--) {
                List<JSONObject> attempt = new ArrayList<>();
                boolean fits = true;
                for (int i = 0; i < own; i++) {
                    CardEntry e = entries.get(i);
                    if (!addContinuationFields(attempt, e.key, e.formattedValue, capacity)) {
                        fits = false;
                        break;
                    }
                }
                if (fits && own < entries.size()) {
                    // Use an ordered JSON array built with reversible escaping so duplicate keys
                    // or whitespace variants can never collide or lose characters.
                    StringBuilder rest = new StringBuilder("[");
                    for (int i = own; i < entries.size(); i++) {
                        if (i > own) rest.append(',');
                        CardEntry e = entries.get(i);
                        rest.append("{\"param\":").append(escapeLiteral(e.key))
                                .append(",\"value\":").append(e.overflowJsonValue).append('}');
                    }
                    rest.append(']');
                    fits = addContinuationFields(attempt, "Other details", rest.toString(), capacity);
                }
                if (fits && attempt.size() <= capacity) detailRows = attempt;
            }
        }
        if (detailRows == null) {
            throw new TakuServices.Failure(
                    "TOO_LARGE_TO_CONFIRM",
                    "This service call has more detail than the confirmation card can show in full (at most "
                            + capacity + " fields of " + FIELD_CHARS + " characters). Nothing was charged. Shorten the request");
        }

        JSONArray fields = new JSONArray();
        for (JSONObject r : headerRows) fields.put(r);
        for (JSONObject r : detailRows) fields.put(r);
        return new JSONObject()
                .put("title", title)
                .put("summary", summary)
                .put("fields", fields)
                .put("confirmLabel", "Confirm");
    }

    /**
     * Reversible JSON-string encoding by Unicode code point: preserves empty strings ({@code ""}),
     * leading/trailing/repeated spaces (via {@code \u0020}), and escapes control, BiDi, supplementary
     * format/tag characters (e.g. U+E0061), and non-ASCII space characters so no two distinct values
     * can render identically on the confirmation card.
     */
    static String escapeLiteral(String raw) {
        String s = raw == null ? "" : raw;
        StringBuilder out = new StringBuilder(s.length() + 2);
        out.append('"');
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == '"') {
                out.append("\\\"");
            } else if (cp == '\\') {
                out.append("\\\\");
            } else if (cp == '\b') {
                out.append("\\b");
            } else if (cp == '\f') {
                out.append("\\f");
            } else if (cp == '\n') {
                out.append("\\n");
            } else if (cp == '\r') {
                out.append("\\r");
            } else if (cp == '\t') {
                out.append("\\t");
            } else if (cp == ' ') {
                boolean edgeOrRepeated = (i == 0 || i + charCount == s.length() || s.charAt(i - 1) == ' ');
                if (edgeOrRepeated) out.append("\\u0020");
                else out.append(' ');
            } else if (needsUnicodeEscape(cp)) {
                if (cp <= 0xFFFF) {
                    out.append(String.format(Locale.US, "\\u%04x", cp));
                } else {
                    out.append(String.format(Locale.US, "\\u%04x\\u%04x",
                            (int) Character.highSurrogate(cp), (int) Character.lowSurrogate(cp)));
                }
            } else {
                out.appendCodePoint(cp);
            }
            i += charCount;
        }
        out.append('"');
        return out.toString();
    }

    private static boolean needsUnicodeEscape(int cp) {
        if (cp < 0x20 || cp == 0x7f) return true;
        if ((cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2066 && cp <= 0x2069)) return true;
        int type = Character.getType(cp);
        return Character.isISOControl(cp)
                || Character.isWhitespace(cp)
                || Character.isSpaceChar(cp)
                || type == Character.FORMAT
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE
                || type == Character.UNASSIGNED;
    }

    private static boolean addContinuationFields(List<JSONObject> rows, String label, String text, int maxRows)
            throws Exception {
        String rawLabel = label == null || label.isEmpty() ? "Value" : label;
        String name = rawLabel;
        String body = text;
        // Preserve full raw parameter names when they would otherwise exceed the 62-char continuation label budget.
        if (rawLabel.length() > 62) {
            name = rawLabel.startsWith("Query.") ? "Query parameter"
                    : rawLabel.startsWith("Field.") ? "Form field" : "Parameter";
            body = rawLabel + " = " + text;
        }
        for (int start = 0, part = 1; start < body.length(); part++) {
            if (rows.size() >= maxRows) return false;
            int end = Math.min(start + FIELD_CHARS, body.length());
            if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
            String partLabel = part == 1 ? name : name + " (" + part + ")";
            rows.add(row(partLabel, body.substring(start, end), "fact"));
            start = end;
        }
        return true;
    }

    static String handedOver(String text, JSONObject note) {
        return note == null ? text : text + "\nhandedOver: " + note;
    }

    static String failure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof TakuServices.Failure) {
            TakuServices.Failure f = (TakuServices.Failure) cause;
            return f.code + ": " + redact(f.getMessage() == null ? f.code : f.getMessage());
        }
        return "SERVICE_ERROR: The service could not complete this right now";
    }

    private static String redact(String s) {
        if (s == null) return "";
        return TakuServices.redactSignedUrls(s)
                .replaceAll("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+", "[Authorization information hidden]")
                .replaceAll("(?i)(Bearer\\s+|(?:token|secret|password|api_key)=)[^\\s&\"']+", "$1[hidden]")
                .replaceAll("sk-[A-Za-z0-9_-]{20,}", "[Key hidden]")
                .replaceAll("apikey_[A-Za-z0-9_-]{8,}", "[Key hidden]");
    }

    private static JSONObject row(String label, String value, String style) throws Exception {
        String safeVal = value == null || value.isBlank() ? "(empty)" : value;
        return new JSONObject().put("label", label).put("value", safeVal).put("style", style);
    }

    private static String optStringArg(JSONObject input, String key, String fallback) {
        if (input == null || !input.has(key) || input.isNull(key)) return fallback;
        Object raw = input.opt(key);
        return raw instanceof String ? (String) raw : fallback;
    }

    private static Object parseJsonValue(String raw, String name) throws TakuServices.Failure {
        Object parsed = TakuServices.parseStrictJsonContainer(raw);
        if (parsed == null) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a valid JSON object or array");
        }
        return parsed;
    }

    private static JSONObject parseJsonObject(String raw, String name) throws TakuServices.Failure {
        Object parsed = TakuServices.parseStrictJsonContainer(raw);
        if (!(parsed instanceof JSONObject)) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a valid JSON object");
        }
        return (JSONObject) parsed;
    }

    private static JSONArray parseJsonArray(String raw, String name) throws TakuServices.Failure {
        Object parsed = TakuServices.parseStrictJsonContainer(raw);
        if (!(parsed instanceof JSONArray)) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a valid JSON array");
        }
        return (JSONArray) parsed;
    }

    private static String clean(String value) {
        if (value == null) return "";
        StringBuilder text = new StringBuilder();
        value.codePoints().forEach(point -> {
            boolean space = Character.isISOControl(point) || Character.isWhitespace(point)
                    || Character.isSpaceChar(point)
                    || (point >= 0x202A && point <= 0x202E)
                    || (point >= 0x2066 && point <= 0x2069);
            if (!space) text.appendCodePoint(point);
            else if (text.length() > 0 && text.charAt(text.length() - 1) != ' ') text.append(' ');
        });
        return text.toString().trim();
    }

    private static String cap(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end).trim() + "…";
    }
}
