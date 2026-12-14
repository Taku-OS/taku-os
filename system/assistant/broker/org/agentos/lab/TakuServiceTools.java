package org.agentos.lab;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Model-facing dynamic tools for Taku Proxy cloud services ({@code taku_service}).
 *
 * <p>Discovery ({@code list_services}, {@code read_docs}) and known-free endpoints
 * (such as {@code hyper3d} {@code /status} and {@code /download}) run directly.
 * Any billable call builds a native {@link PhoneConfirmation} card pinning exact arguments
 * and attached file SHA-256 digests, and runs only after the user confirms.
 */
final class TakuServiceTools {
    static final String NAMESPACE = "taku_service";
    private static final int CARD_FIELDS = 8;
    private static final int FIELD_CHARS = 480;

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
        tools.put(tool("call",
                "Call an endpoint on https://worker.taku.ai/service/<service><path> using the phone owner's Taku account. "
                        + "Read docs first. Free endpoints (hyper3d /status, /download) run immediately; billable endpoints (such as hyper3d /rodin, 108 credits) show a native confirmation card first. "
                        + "Pass either json_body (for application/json) OR fields_json/files_json (for multipart/form-data uploads from allowed phone paths). "
                        + "Pass save_dir on download endpoints (e.g. hyper3d /download) to download artifacts directly to disk without exposing signed URLs. "
                        + "Never retry a billable call after OUTCOME_UNKNOWN without checking status first.",
                new JSONObject()
                        .put("service", new JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Service id, e.g. hyper3d"))
                        .put("method", new JSONObject().put("type", "string").put("maxLength", 8)
                                .put("description", "HTTP method: POST or GET"))
                        .put("path", new JSONObject().put("type", "string").put("maxLength", 200)
                                .put("description", "Endpoint path starting with /, e.g. /rodin, /status, /download"))
                        .put("json_body", new JSONObject().put("type", "string").put("maxLength", 64000)
                                .put("description", "JSON object string for application/json calls, or empty string when using multipart/GET"))
                        .put("fields_json", new JSONObject().put("type", "string").put("maxLength", 16000)
                                .put("description", "JSON object of multipart form fields (e.g. {\"tier\":\"Gen-2.5-High\",\"prompt\":\"...\"}), or empty string"))
                        .put("files_json", new JSONObject().put("type", "string").put("maxLength", 8000)
                                .put("description", "JSON array of multipart files [{\"field\":\"images\",\"path\":\"/sdcard/...\"}], or empty string"))
                        .put("query_json", new JSONObject().put("type", "string").put("maxLength", 2048)
                                .put("description", "JSON object of URL query parameters, or empty string"))
                        .put("save_dir", new JSONObject().put("type", "string").put("maxLength", 512)
                                .put("description", "Absolute directory under /data/local/agentos/work or /sdcard to save returned artifact files, or empty string"))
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

    /** {@code list_services}, {@code read_docs}, or {@code call}; empty for anything else. */
    static String name(JSONObject call) {
        String tool = call.optString("tool");
        if (tool.startsWith(NAMESPACE + ".") || tool.startsWith(NAMESPACE + "/")) {
            tool = tool.substring(NAMESPACE.length() + 1);
        } else if (tool.startsWith(NAMESPACE + "__")) {
            tool = tool.substring(NAMESPACE.length() + 2);
        } else if (!NAMESPACE.equals(call.optString("namespace"))) {
            return "";
        }
        return "list_services".equals(tool) || "read_docs".equals(tool) || "call".equals(tool) ? tool : "";
    }

    /** Converts flat model tool arguments into the structured broker control input for {@code call}. */
    static JSONObject toCallControl(JSONObject input) throws Exception {
        if (input == null) throw new TakuServices.Failure("INVALID_ARGUMENT", "Arguments required");
        JSONObject out = new JSONObject()
                .put("action", "call")
                .put("service", input.optString("service", "").trim())
                .put("method", input.optString("method", "POST").trim())
                .put("path", input.optString("path", "").trim());

        String jsonBody = input.optString("json_body", "").trim();
        if (!jsonBody.isEmpty()) {
            out.put("body", parseJsonValue(jsonBody, "json_body"));
        }
        String fieldsJson = input.optString("fields_json", "").trim();
        if (!fieldsJson.isEmpty()) {
            out.put("fields", parseJsonObject(fieldsJson, "fields_json"));
        }
        String filesJson = input.optString("files_json", "").trim();
        if (!filesJson.isEmpty()) {
            out.put("files", parseJsonArray(filesJson, "files_json"));
        }
        String queryJson = input.optString("query_json", "").trim();
        if (!queryJson.isEmpty()) {
            out.put("query", parseJsonObject(queryJson, "query_json"));
        }
        String saveDir = input.optString("save_dir", "").trim();
        if (!saveDir.isEmpty()) {
            out.put("saveDir", saveDir);
        }
        String requestId = input.optString("request_id", "").trim();
        if (!requestId.isEmpty()) {
            out.put("requestId", requestId);
        }
        return out;
    }

    static JSONObject run(TakuServices services, String name, JSONObject input, boolean confirmed, String pin) throws Exception {
        switch (name) {
            case "list_services":
                return services.control(new JSONObject()
                        .put("action", "catalog")
                        .put("query", input.optString("query", "")));
            case "read_docs":
                return services.control(new JSONObject()
                        .put("action", "docs")
                        .put("service", input.optString("service", "")));
            case "call":
                JSONObject call = toCallControl(input);
                if (confirmed) {
                    call.put("confirmed", true);
                    if (pin != null && !pin.isEmpty()) call.put("pin", pin);
                }
                return services.control(call);
            default:
                throw new TakuServices.Failure("UNKNOWN_TOOL", "Unknown taku_service tool");
        }
    }

    static String refusal(String mode, boolean free, String service, String path) {
        if ("readOnly".equals(mode) && !free) {
            return "This conversation is read-only; billable call /service/" + service + path + " was blocked. Nothing was charged";
        }
        return null;
    }

    /** Builds the native confirmation card for a paid service call. */
    static JSONObject card(TakuServices.PreparedCall call) throws Exception {
        String title = cap("Run " + call.service + " " + call.path, 120);
        String acct = call.accountLabel.isEmpty() ? "" : " (" + cap(call.accountLabel, 100) + ")";
        String summary = cap("Taku will call /service/" + call.service + call.path + " on your Taku account" + acct + ".", 300);

        List<JSONObject> rows = new ArrayList<>();
        rows.add(row("Estimated cost", call.estimatedCost, "notice"));
        rows.add(row("Endpoint", call.method + " /service/" + call.service + call.path, "fact"));

        if (!call.fields.isEmpty()) {
            for (Map.Entry<String, String> entry : call.fields.entrySet()) {
                if (rows.size() >= CARD_FIELDS - (call.files.isEmpty() ? 0 : 1) - (call.saveDir == null ? 0 : 1)) {
                    break;
                }
                rows.add(row(cap(entry.getKey(), 70), cap(clean(entry.getValue()), FIELD_CHARS), "fact"));
            }
        } else if (call.jsonBody != null && !call.jsonBody.isEmpty()) {
            rows.add(row("Body", cap(clean(call.jsonBody), FIELD_CHARS), "fact"));
        }

        if (!call.files.isEmpty() && rows.size() < CARD_FIELDS) {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < call.files.size(); i++) {
                if (i > 0) names.append(", ");
                TakuServices.UploadFile f = call.files.get(i);
                names.append(f.filename).append(" (").append(formatBytes(f.length)).append(")");
            }
            rows.add(row("Files", cap(names.toString(), FIELD_CHARS), "fact"));
        }

        if (call.saveDir != null && rows.size() < CARD_FIELDS) {
            rows.add(row("Save to", cap(call.saveDir.getPath(), FIELD_CHARS), "fact"));
        }

        JSONArray fields = new JSONArray();
        for (int i = 0; i < Math.min(rows.size(), CARD_FIELDS); i++) {
            fields.put(rows.get(i));
        }
        return new JSONObject()
                .put("title", title)
                .put("summary", summary)
                .put("fields", fields)
                .put("confirmLabel", "Confirm");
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
        return s.replaceAll("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+", "[Authorization information hidden]")
                .replaceAll("(?i)(Bearer\\s+|(?:token|secret|password|api_key)=)[^\\s&\"']+", "$1[hidden]")
                .replaceAll("sk-[A-Za-z0-9_-]{20,}", "[Key hidden]")
                .replaceAll("apikey_[A-Za-z0-9_-]{8,}", "[Key hidden]");
    }

    private static JSONObject row(String label, String value, String style) throws Exception {
        String safeVal = value == null || value.isBlank() ? "(empty)" : value;
        return new JSONObject().put("label", label).put("value", safeVal).put("style", style);
    }

    private static Object parseJsonValue(String raw, String name) throws TakuServices.Failure {
        try {
            if (raw.startsWith("{")) return new JSONObject(raw);
            if (raw.startsWith("[")) return new JSONArray(raw);
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a JSON object or array");
        } catch (TakuServices.Failure f) {
            throw f;
        } catch (Exception bad) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " is not valid JSON");
        }
    }

    private static JSONObject parseJsonObject(String raw, String name) throws TakuServices.Failure {
        try {
            return new JSONObject(raw);
        } catch (Exception bad) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a JSON object");
        }
    }

    private static JSONArray parseJsonArray(String raw, String name) throws TakuServices.Failure {
        try {
            return new JSONArray(raw);
        } catch (Exception bad) {
            throw new TakuServices.Failure("INVALID_ARGUMENT", name + " must be a JSON array");
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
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
