package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Broker-registered model tool (`genui`) for discovering, reusing, compiling, opening,
 * inspecting, and operating on-device NSH TSX GenUI projects across Chat, Panels, and Home Feed.
 */
final class PhoneGenUi {
    private static final String OPEN_ACCESS_URI = "content://org.agentos.assistant.open-access";
    private static final Map<String, String> ACTIVE_TURN_BUILDS = new ConcurrentHashMap<>();

    private PhoneGenUi() {}

    static JSONObject definition() throws Exception {
        JSONObject props = new JSONObject()
            .put("action", new JSONObject()
                .put("type", "string")
                .put("enum", new JSONArray()
                    .put("capabilities")
                    .put("find_projects")
                    .put("get_project")
                    .put("submit_project")
                    .put("list_builds")
                    .put("get_build")
                    .put("cancel_build")
                    .put("open_build")
                    .put("get_view")
                    .put("push_data")
                    .put("dispatch_operation")
                    .put("get_receipt")))
            .put("presentationRef", new JSONObject().put("type", "string").put("maxLength", 200))
            .put("query", new JSONObject().put("type", "string").put("maxLength", 200))
            .put("cursor", new JSONObject().put("type", "string").put("maxLength", 64))
            .put("projectId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("projectRevision", new JSONObject().put("type", "integer").put("minimum", 1))
            .put("expectedProjectRevision", new JSONObject().put("type", "integer").put("minimum", 0))
            .put("expectedDataRevision", new JSONObject().put("type", "integer").put("minimum", 0))
            .put("requestId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("buildId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("operationId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("receiptId", new JSONObject().put("type", "string").put("maxLength", 128))
            .put("fallbackText", new JSONObject().put("type", "string").put("maxLength", 4000))
            .put("project", new JSONObject().put("type", "object"))
            .put("derivedFrom", new JSONObject().put("type", "object"))
            .put("params", new JSONObject().put("type", "object"))
            .put("data", new JSONObject().put("type", "object"))
            .put("args", new JSONObject().put("type", "object"));

        return PhoneNativeTools.tool(
            "genui",
            "Discover, reuse, compile on-device, inspect, and interact with global NSH TSX GenUI embedded inline inside Taku Chat, Panels, and Home Feed. "
                + "Target surface via presentationRef: omit (default chat:<threadId>:<turnId>) to render INLINE inside this Chat reply; "
                + "use 'panel:<slug>' to automatically publish/update a live inline Panel page on the user's Panels screen; "
                + "use 'feed:<slug>' to automatically publish a live inline card on Home Feed. "
                + "Do NOT call open_build for normal Chat, Panels, or Home Feed cards — they render inline inside Taku directly. "
                + "Before authoring a new NSH TSX project, call find_projects to reuse a matching owner project revision. "
                + "IMPORTANT NSH v0.10.1 syntax: import { host, mount, signal, Text, View, Scroll, Canvas, List } from \"nsh\"; "
                + "read signals with s() and write with s.set(next) (NEVER s.value or React useState); "
                + "ALWAYS call mount(App); at the bottom of App.tsx (export default alone renders blank); "
                + "for bar charts import { Plot, Bar, Grid, PlotAxis } from \"nsh/base/plot\" with <Plot data={rows} xScale={{ type: \"band\", paddingInner: 0.3, paddingOuter: 0.2 }} yScale={{ type: \"linear\", domain: [lo, hi] }} style={{ height: 180 }}><Bar value=\"temp\" cornerRadii={4} style={{ fill: \"#FF5A1F\" }} /><PlotAxis placement=\"bottom\" /><PlotAxis placement=\"left\" /></Plot>. "
                + "Submit complete snapshots (entry, files, optional assets, purpose, inputContract, operationContract, reusable) or reuse {projectId, projectRevision}.",
            props,
            "action");
    }

    static JSONObject execute(JSONObject call) throws Exception {
        JSONObject args = call.optJSONObject("arguments");
        if (args == null) return PhoneNativeTools.failure("INVALID_ARGUMENT");
        String action = args.optString("action", "").trim();
        String threadId = call.optString("threadId", "");
        String turnId = call.optString("turnId", "");
        String defaultRef = (!threadId.isEmpty() && !turnId.isEmpty())
            ? "chat:" + threadId + ":" + turnId
            : "chat:default";

        String method;
        JSONObject payload = new JSONObject();
        String preassignedBuildId = null;
        switch (action) {
            case "capabilities":
                method = "genui/capabilities";
                break;
            case "find_projects":
                method = "genui/projects/find";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                if (args.has("query")) payload.put("query", args.optString("query", ""));
                if (args.has("cursor")) payload.put("cursor", args.optString("cursor", ""));
                break;
            case "get_project":
                method = "genui/projects/get";
                payload.put("projectId", args.optString("projectId", ""));
                payload.put("projectRevision", args.optLong("projectRevision", -1L));
                break;
            case "submit_project":
                method = "genui/builds/submit";
                preassignedBuildId = "bld-" + UUID.randomUUID().toString().substring(0, 12);
                payload.put("buildId", preassignedBuildId);
                payload.put("requestId", args.optString("requestId", UUID.randomUUID().toString()));
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                if (!threadId.isEmpty()) payload.put("threadId", threadId);
                if (!turnId.isEmpty()) payload.put("turnId", turnId);
                payload.put("expectedProjectRevision", args.optLong("expectedProjectRevision", 0L));
                if (args.has("project")) payload.put("project", args.getJSONObject("project"));
                if (args.has("derivedFrom")) payload.put("derivedFrom", args.getJSONObject("derivedFrom"));
                if (args.has("params")) payload.put("params", args.getJSONObject("params"));
                if (args.has("fallbackText")) payload.put("fallbackText", args.optString("fallbackText", ""));
                break;
            case "list_builds":
                method = "genui/builds/list";
                if (args.has("presentationRef")) payload.put("presentationRef", args.optString("presentationRef", ""));
                if (args.has("cursor")) payload.put("cursor", args.optString("cursor", ""));
                break;
            case "get_build":
                method = "genui/builds/get";
                payload.put("buildId", args.optString("buildId", ""));
                break;
            case "cancel_build":
                method = "genui/builds/cancel";
                payload.put("buildId", args.optString("buildId", ""));
                payload.put("requestId", args.optString("requestId", UUID.randomUUID().toString()));
                break;
            case "open_build":
                method = "genui/builds/open";
                payload.put("buildId", args.optString("buildId", ""));
                break;
            case "get_view":
                method = "genui/views/get";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                break;
            case "push_data":
                method = "genui/views/pushData";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                if (args.has("data")) payload.put("data", args.getJSONObject("data"));
                break;
            case "dispatch_operation":
                method = "genui/views/dispatch";
                payload.put("presentationRef", args.optString("presentationRef", defaultRef));
                payload.put("projectRevision", args.optLong("projectRevision", -1L));
                payload.put("requestId", args.optString("requestId", UUID.randomUUID().toString()));
                payload.put("operationId", args.optString("operationId", ""));
                payload.put("args", args.optJSONObject("args") != null ? args.optJSONObject("args") : new JSONObject());
                if (args.has("expectedDataRevision")) {
                    payload.put("expectedDataRevision", args.optLong("expectedDataRevision", 0L));
                }
                break;
            case "get_receipt":
                method = "genui/views/receipts/get";
                payload.put("receiptId", args.optString("receiptId", ""));
                break;
            default:
                return PhoneNativeTools.failure("UNKNOWN_ACTION");
        }

        if ("submit_project".equals(action) && preassignedBuildId != null && !turnId.isEmpty()) {
            ACTIVE_TURN_BUILDS.put(turnId, preassignedBuildId);
        }
        JSONObject env;
        try {
            env = callOpenAccess(method, payload);
        } catch (IOException err) {
            if (preassignedBuildId != null && !turnId.isEmpty()) {
                ACTIVE_TURN_BUILDS.remove(turnId, preassignedBuildId);
            }
            throw err;
        }
        if ("submit_project".equals(action) && env.optBoolean("ok", false)) {
            JSONObject res = env.optJSONObject("result");
            if (res != null && !turnId.isEmpty()) {
                String bId = res.optString("buildId", "");
                if (!bId.isEmpty()) ACTIVE_TURN_BUILDS.put(turnId, bId);
            }
        }
        return env.optBoolean("ok", false)
            ? PhoneNativeTools.text(env.toString())
            : PhoneNativeTools.failure(env.toString());
    }

    static void clearTurnBuild(String turnId) {
        if (turnId != null && !turnId.isEmpty()) ACTIVE_TURN_BUILDS.remove(turnId);
    }

    static void cancelTurnBuild(String turnId) {
        if (turnId == null || turnId.isEmpty()) return;
        String buildId = ACTIVE_TURN_BUILDS.remove(turnId);
        if (buildId == null) return;
        try {
            callOpenAccess("genui/builds/cancel", new JSONObject()
                .put("buildId", buildId)
                .put("requestId", "cancel-" + turnId));
        } catch (Exception ignored) {}
    }

    private static JSONObject callOpenAccess(String method, JSONObject payload) throws IOException {
        Process proc = new ProcessBuilder(
            "/system/bin/content", "call",
            "--uri", OPEN_ACCESS_URI,
            "--method", method,
            "--arg", payload.toString()
        ).redirectErrorStream(true).start();
        byte[] raw = proc.getInputStream().readAllBytes();
        try {
            proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("INTERRUPTED");
        }
        String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        int idx = text.indexOf("result=");
        if (idx < 0) {
            throw new IOException("GENUI_COORDINATOR_UNAVAILABLE");
        }
        String json = text.substring(idx + 7).trim();
        if (json.endsWith("}]")) json = json.substring(0, json.length() - 2);
        try {
            return new JSONObject(json);
        } catch (Exception e) {
            throw new IOException("GENUI_INVALID_RESPONSE");
        }
    }
}
